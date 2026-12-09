import android.content.Context;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import dev.notune.transcribe.DictationStages;
import dev.notune.transcribe.RecordTap;
import dev.notune.transcribe.RecordTap.Action;
import dev.notune.transcribe.cleanup.CleanupNative;
import dev.notune.transcribe.cleanup.CleanupModelStore;
import dev.notune.transcribe.cleanup.CleanupPipeline;

/** JVM self-check of the tap contract and of recovery from every phase. */
public final class TapHarness {
    private static int passed;
    private static int failed;

    private TapHarness() {
    }

    private static void check(String id, boolean ok, String expected, String actual) {
        System.out.println((ok ? "PASS " : "FAIL ") + id
                + " expected=[" + expected + "] actual=[" + actual + "]");
        if (ok) passed++;
        else failed++;
    }

    private static Action expected(boolean recording, DictationStages.Phase phase,
                                   boolean micGranted, boolean hasModel) {
        if (recording) return Action.STOP;
        if (phase != DictationStages.Phase.IDLE) return Action.UNSTICK;
        if (!micGranted) return Action.NEED_PERMISSION;
        if (!hasModel) return Action.NO_MODEL;
        return Action.START;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) System.out.println("ERROR sink timeout");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static void main(String[] args) throws Exception {
        // Exhaustive contract: 5 phases x recording x permission x model.
        int matrix = 0;
        for (DictationStages.Phase phase : DictationStages.Phase.values()) {
            for (boolean recording : new boolean[]{false, true}) {
                for (boolean mic : new boolean[]{false, true}) {
                    for (boolean model : new boolean[]{false, true}) {
                        Action want = expected(recording, phase, mic, model);
                        Action got = RecordTap.decide(recording, phase, mic, model);
                        check("matrix-" + (++matrix) + "-" + phase + "-r" + recording
                                + "-m" + mic + "-x" + model, want == got,
                                want.name(), String.valueOf(got));
                    }
                }
            }
        }

        // T1: an idle tap starts, then the phase becomes LISTENING.
        DictationStages t1 = new DictationStages();
        check("T1-idle-tap-starts",
                RecordTap.decide(false, t1.phase(), true, true) == Action.START,
                "START", String.valueOf(RecordTap.decide(false, t1.phase(), true, true)));
        t1.recordingStarted();
        check("T1-recording-listening", t1.phase() == DictationStages.Phase.LISTENING
                && t1.busy(), "LISTENING and busy", t1.phase() + " busy=" + t1.busy());

        // T2: while recording, stop wins regardless of phase/permission/model.
        Action t2 = RecordTap.decide(true, t1.phase(), false, false);
        check("T2-listening-tap-stops", t2 == Action.STOP, "STOP", String.valueOf(t2));

        // T3: a second tap while stopping unsticks; the following tap starts.
        DictationStages t3 = new DictationStages();
        t3.recordingStarted();
        t3.recordingStopped();
        check("T3-phase-is-STT", t3.phase() == DictationStages.Phase.STT,
                "STT", String.valueOf(t3.phase()));
        Action first = RecordTap.decide(false, t3.phase(), true, true);
        check("T3-first-tap-unsticks", first == Action.UNSTICK,
                "UNSTICK", String.valueOf(first));
        t3.reset();
        Action second = RecordTap.decide(false, t3.phase(), true, true);
        check("T3-second-tap-starts", second == Action.START,
                "START", String.valueOf(second));
        t3.recordingStarted();
        check("T3-recovered-not-stuck", t3.busy() && t3.phase() == DictationStages.Phase.LISTENING,
                "LISTENING and busy", t3.phase() + " busy=" + t3.busy());

        // T4: a tap during cleanup unsticks; reset leaves a usable UI.
        DictationStages t4 = new DictationStages();
        t4.recordingStarted();
        t4.recordingStopped();
        t4.stage2Started();
        Action t4tap = RecordTap.decide(false, t4.phase(), true, true);
        check("T4-tap-while-cleaning", t4tap == Action.UNSTICK,
                "UNSTICK", String.valueOf(t4tap));
        t4.reset();
        check("T4-reset-clears-cleaning", t4.phase() == DictationStages.Phase.IDLE
                && !t4.busy() && !t4.cleaningUp(), "IDLE, !busy, !cleaningUp",
                t4.phase() + " busy=" + t4.busy() + " cleaningUp=" + t4.cleaningUp());

        // T5: the 20 s watchdog always delivers; the user can tap out meanwhile.
        Context ctx = new Context();
        CleanupModelStore.ENABLED = true;
        CleanupModelStore.EXISTS = true;
        CleanupNative.reset();
        CleanupNative.RET = "Hola.";
        CleanupNative.SLEEP_MS = 23000;
        DictationStages t5 = new DictationStages();
        t5.stage2Started();
        CountDownLatch sink = new CountDownLatch(1);
        AtomicReference<String> delivered = new AtomicReference<>("<no sink call>");
        CleanupPipeline.cleanAsync(ctx, "Hola, hola, hola, hola.", text -> {
            delivered.set(text);
            sink.countDown();
        });
        AtomicBoolean tapDuringWait = new AtomicBoolean(false);
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        tapDuringWait.set(RecordTap.decide(false, t5.phase(), true, true) == Action.UNSTICK);
        check("T5-tap-during-timeout-unsticks", tapDuringWait.get(), "true", "" + tapDuringWait.get());
        check("T5-cleanup-still-busy", t5.busy(), "true", "" + t5.busy());
        await(sink);
        check("T5-timeout-sink-arrived", sink.getCount() == 0, "true", "" + (sink.getCount() == 0));
        check("T5-timeout-text-deterministic", "Hola.".equals(delivered.get()),
                "Hola.", delivered.get());
        t5.reset();
        check("T5-recovery-allows-start", t5.phase() == DictationStages.Phase.IDLE
                && RecordTap.decide(false, t5.phase(), true, true) == Action.START,
                "IDLE then START", t5.phase() + " tap="
                        + RecordTap.decide(false, t5.phase(), true, true));

        // T6: a native link error also delivers and resets to IDLE.
        CleanupNative.reset();
        CleanupNative.LINK_ERROR = true;
        DictationStages t6 = new DictationStages();
        t6.stage2Started();
        CountDownLatch fallback = new CountDownLatch(1);
        AtomicReference<String> fallbackText = new AtomicReference<>("<no sink call>");
        CleanupPipeline.cleanAsync(ctx, "Hola, hola, hola, hola.", text -> {
            fallbackText.set(text);
            fallback.countDown();
        });
        await(fallback);
        check("T6-fallback-delivered", fallback.getCount() == 0
                && fallbackText.get() != null && !fallbackText.get().trim().isEmpty(),
                "non-empty sink text", String.valueOf(fallbackText.get()));
        t6.reset();
        check("T6-reset-idle", t6.phase() == DictationStages.Phase.IDLE,
                "IDLE", String.valueOf(t6.phase()));

        // T7: no model never gates an unconditional stop.
        Action t7 = RecordTap.decide(true, DictationStages.Phase.IDLE, false, false);
        check("T7-no-model-never-blocks-stop", t7 == Action.STOP,
                "STOP", String.valueOf(t7));

        System.out.println("RESULT " + passed + " pass / " + failed + " fail");
        if (failed > 0) System.exit(1);
    }
}
