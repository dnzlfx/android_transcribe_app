import android.content.Context;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import dev.notune.transcribe.DictationStages;
import dev.notune.transcribe.cleanup.CleanupNative;
import dev.notune.transcribe.cleanup.CleanupModelStore;
import dev.notune.transcribe.cleanup.CleanupPipeline;

/** JVM self-check of the three dictation fixes; run via tools/cleanup-harness/run.sh. */
public final class DictationHarness {
    private static int passed;
    private static int failed;

    private DictationHarness() {
    }

    private static void check(String id, boolean ok, String expected, String actual) {
        System.out.println((ok ? "PASS " : "FAIL ") + id
                + " expected=[" + expected + "] actual=[" + actual + "]");
        if (ok) passed++;
        else failed++;
    }

    private static String clean(Context ctx, String input, String nativeRet) {
        CleanupNative.reset();
        CleanupNative.RET = nativeRet;
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> got = new AtomicReference<>("<no sink call>");
        CleanupPipeline.cleanAsync(ctx, input, text -> {
            got.set(text);
            latch.countDown();
        });
        await(latch);
        return got.get();
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) System.out.println("ERROR sink timeout");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static void main(String[] args) throws Exception {
        Context ctx = new Context();
        CleanupModelStore.ENABLED = true;
        CleanupModelStore.EXISTS = true;

        // 1. Thirteen consecutive "yo".
        String in1 = "yo, yo, yo, yo, yo, yo, yo, yo, yo, yo, yo, yo, yo estoy bien";
        check("1-word-repetition", "yo estoy bien".equals(clean(ctx, in1, "yo estoy bien")),
                "yo estoy bien", clean(ctx, in1, "yo estoy bien"));

        // 2. Four consecutive "hola" in one clause.
        String in2 = "Hola, hola, hola, hola.";
        String out2 = clean(ctx, in2, "Hola.");
        check("2-short-phrase-repetition", "Hola.".equals(out2), "Hola.", out2);

        // 3. Collapse + isolated filler must leave the control case accepted.
        String in3 = "Está bien, este, está bien, este.";
        String out3 = clean(ctx, in3, "Está bien.");
        check("3-collapse-and-filler", "Está bien.".equals(out3), "Está bien.", out3);

        // 4-6. More collapse cases, and a no-change regression.
        String out4 = clean(ctx, "ya está, ya está, bien", "ya está, bien");
        check("4-phrase-repetition", "ya está, bien".equals(out4), "ya está, bien", out4);
        String out5 = clean(ctx, "otra cosa, otra cosa, noté que", "otra cosa, noté que");
        check("5-phrase-repetition", "otra cosa, noté que".equals(out5),
                "otra cosa, noté que", out5);
        String in6 = "está bien, pero está mal";
        String out6 = clean(ctx, in6, in6);
        check("6-unrelated-repetition-intact", in6.equals(out6), in6, out6);

        // Extra guardrails: filler-looking words in context and clause boundaries.
        String likeOut = clean(ctx, "I like, like, this", "I like, this");
        check("10-like-verb-kept", "I like, this".equals(likeOut), "I like, this", likeOut);
        String esteOut = clean(ctx, "este teléfono", "este teléfono");
        check("10-este-determiner-kept", "este teléfono".equals(esteOut),
                "este teléfono", esteOut);
        String sentences = "Está bien. Está bien.";
        String sentencesOut = clean(ctx, sentences, sentences);
        check("10-clause-boundary-kept", sentences.equals(sentencesOut),
                sentences, sentencesOut);

        // 7. Language guard: Spanish in, English/Cyrillic model output rejected.
        String es = "hola que tal como estas muy amable";
        String out7 = clean(ctx, es, "hello how are you very kind");
        check("7-language-guard-en", es.equals(out7), es, out7);
        String out7b = clean(ctx, es, "привет как дела");
        check("7b-language-guard-cyrillic", es.equals(out7b), es, out7b);

        // 8. Clean text is unchanged, with model and with cleanup disabled.
        String cleanText = "Hola, ¿qué tal? Estás muy amable.";
        String out8 = clean(ctx, cleanText, cleanText);
        check("8-clean-text-end-to-end", cleanText.equals(out8), cleanText, out8);
        CleanupModelStore.ENABLED = false;
        String out8b = clean(ctx, cleanText, cleanText);
        check("8b-clean-text-disabled", cleanText.equals(out8b), cleanText, out8b);

        // 9(i). Disabled cleanup: cleaning flag survives Ready until commit.
        DictationStages s1 = new DictationStages();
        s1.stage2Started();
        check("9i-cleaning-after-stage2", s1.cleaningUp(), "true", "" + s1.cleaningUp());
        s1.stage1Done();
        check("9i-cleaning-after-ready", s1.cleaningUp(), "true", "" + s1.cleaningUp());
        AtomicBoolean busyBeforeCommit1 = new AtomicBoolean(false);
        AtomicReference<String> delivered1 = new AtomicReference<>("<none>");
        CleanupPipeline.cleanAsync(ctx, "ya está, ya está, bien", text -> {
            busyBeforeCommit1.set(s1.busy());
            delivered1.set(text);
            s1.committed();
        });
        check("9i-busy-before-commit", busyBeforeCommit1.get(), "true", "" + busyBeforeCommit1.get());
        check("9i-delivered-collapsed", "ya está, bien".equals(delivered1.get()), "ya está, bien", delivered1.get());
        check("9i-idle-after-commit", !s1.busy(), "false", "" + s1.busy());

        // 9(ii). Successful cleanup: same phase order, clean text delivered.
        CleanupModelStore.ENABLED = true;
        DictationStages s2 = new DictationStages();
        s2.stage2Started();
        s2.stage1Done();
        check("9ii-cleaning-after-ready", s2.cleaningUp(), "true", "" + s2.cleaningUp());
        AtomicBoolean busyBeforeCommit2 = new AtomicBoolean(false);
        AtomicReference<String> delivered2 = new AtomicReference<>("<none>");
        CleanupNative.reset();
        CleanupNative.RET = "Hola.";
        CountDownLatch latch2 = new CountDownLatch(1);
        CleanupPipeline.cleanAsync(ctx, "Hola, hola, hola, hola.", text -> {
            busyBeforeCommit2.set(s2.busy());
            delivered2.set(text);
            s2.committed();
            latch2.countDown();
        });
        await(latch2);
        check("9ii-busy-before-commit", busyBeforeCommit2.get(), "true", "" + busyBeforeCommit2.get());
        check("9ii-delivered-clean", "Hola.".equals(delivered2.get()), "Hola.", delivered2.get());
        check("9ii-idle-after-commit", !s2.busy(), "false", "" + s2.busy());

        // The composed prompt must keep both instructions verbatim.
        String prompt = CleanupNative.LAST_PROMPT == null ? "<none>" : CleanupNative.LAST_PROMPT;
        check("9-prompt-same-language",
                prompt.contains("Devuelve el texto en el mismo idioma de la entrada"),
                "contains 'Devuelve el texto en el mismo idioma de la entrada'", prompt);
        check("9-prompt-no-translate", prompt.contains("No traduzcas, no resumas"),
                "contains 'No traduzcas, no resumas'", prompt);

        // 9(iii). Timeout (~20 s): busy is sampled every 200 ms until the sink fires.
        DictationStages s3 = new DictationStages();
        s3.stage2Started();
        CleanupNative.reset();
        CleanupNative.RET = "Hola.";
        CleanupNative.SLEEP_MS = 23000;
        CountDownLatch sinkFired = new CountDownLatch(1);
        AtomicBoolean sinkReached = new AtomicBoolean(false);
        AtomicBoolean stayedBusy = new AtomicBoolean(true);
        AtomicBoolean busyAtSink = new AtomicBoolean(false);
        AtomicInteger samples = new AtomicInteger();
        AtomicReference<String> delivered3 = new AtomicReference<>("<none>");
        Thread sampler = new Thread(() -> {
            try {
                while (!sinkReached.get() && !sinkFired.await(200, TimeUnit.MILLISECONDS)) {
                    samples.incrementAndGet();
                    if (!s3.busy()) stayedBusy.set(false);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        sampler.start();
        CleanupPipeline.cleanAsync(ctx, "Hola, hola, hola, hola.", text -> {
            sinkReached.set(true);
            busyAtSink.set(s3.busy());
            delivered3.set(text);
            s3.committed();
            sinkFired.countDown();
        });
        boolean arrived = sinkFired.await(30, TimeUnit.SECONDS);
        sampler.join(2000);
        check("9iii-sink-arrived", arrived, "true", "" + arrived);
        check("9iii-busy-until-sink", stayedBusy.get() && busyAtSink.get(),
                "busy in all " + samples.get() + " samples and at sink",
                "stayedBusy=" + stayedBusy.get() + ", busyAtSink=" + busyAtSink.get()
                        + ", samples=" + samples.get());
        check("9iii-timeout-delivered-collapsed", "Hola.".equals(delivered3.get()),
                "Hola.", delivered3.get());
        check("9iii-idle-after-commit", !s3.busy(), "false", "" + s3.busy());
        System.out.println("SAMPLES " + samples.get() + " (200 ms each)");

        System.out.println("RESULT " + passed + " pass / " + failed + " fail");
        if (failed > 0) System.exit(1);
    }
}
