package dev.notune.transcribe.cleanup;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stage 2 of the dictation pipeline. Stage 1 (the speech engine) produces the
 * raw transcript and goes idle; only then does this class run the optional
 * cleanup model over that text, and the caller publishes the result.
 *
 * <p>Sequence per call, off the UI thread: read the active mode, apply the
 * mode's deterministic word replacements, compose the system prompt, call
 * {@link CleanupNative#nativeClean} under a hard 20 s timeout, sanitise what
 * came back. Every failure path (timeout, exception, missing library, empty or
 * suspicious output) falls back to the text that went in, so a dictation is
 * never lost and never delivered empty.
 *
 * <p>One inference at a time per process: the work runs on a single-thread
 * executor, so two dictations can never have two models loaded at once.
 */
public final class CleanupPipeline {

    private static final String TAG = "CleanupPipeline";

    /** Base instruction; a mode may override only what it names explicitly. */
    private static final String BASE_META_PROMPT =
            "Eres un corrector de dictado. Devuelve únicamente el texto corregido, sin comentarios. "
            + "Quita muletillas y repeticiones (español e inglés), corrige mayúsculas iniciales y "
            + "puntuación, y suprime cualquier bloque de razonamiento. No traduzcas, no resumas y no "
            + "cambies el vocabulario ni el tono.";

    private static final long TIMEOUT_SECONDS = 20;
    private static final double MIN_RATIO = 0.4;
    private static final double MAX_RATIO = 2.5;
    private static final double MIN_WORDS_KEPT = 0.7;
    /** The only mode allowed to translate and compress, so it is the only one
     *  exempt from the "must still contain the spoken words" check. */
    private static final String TOKEN_SAVER_MODE = "token_saver";
    private static final String DEFAULT_MODE = "base";

    private static final String MODE_FILE = "cleanup_mode";
    private static final String MODES_DIR = "cleanup/modes";

    /** Mode ids come from a file, so they are validated before being used as a path. */
    private static final Pattern MODE_ID = Pattern.compile("[a-z0-9_]{1,32}");

    private static final String[] ROLE_PREFIXES = {"assistant:", "usuario:"};
    private static final String[] META_PREFIXES = {
            "Aquí está", "Aquí tienes", "Here is", "Here's",
            "Texto corregido", "Corrected text", "Sure,", "Claro,"};

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "cleanup");
        t.setDaemon(true);
        return t;
    });

    /** Waits on the {@link Future} without blocking either the UI or {@link #WORKER}. */
    private static final ExecutorService WATCHDOG = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "cleanup-wait");
        t.setDaemon(true);
        return t;
    });

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private CleanupPipeline() {
    }

    /**
     * Runs stage 2 when the cleanup model is enabled and hands the text to
     * {@code sink} on the main thread. {@code raw} is passed through unchanged
     * when cleanup is off or anything fails.
     */
    public static void cleanAsync(Context ctx, String raw, Consumer<String> sink) {
        final Context app = ctx.getApplicationContext();
        if (raw == null || raw.trim().isEmpty()
                || !CleanupModelStore.isEnabled(app) || !CleanupModelStore.exists(app)) {
            deliver(sink, raw);
            return;
        }
        final Future<String> future = WORKER.submit(() -> run(app, raw));
        WATCHDOG.execute(() -> {
            String out;
            try {
                out = future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                Log.w(TAG, "cleanup timed out after " + TIMEOUT_SECONDS + " s; using raw text");
                out = raw;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                out = raw;
            } catch (ExecutionException e) {
                Log.w(TAG, "cleanup failed; using raw text", e.getCause());
                out = raw;
            }
            deliver(sink, out);
        });
    }

    private static void deliver(Consumer<String> sink, String text) {
        MAIN.post(() -> sink.accept(text));
    }

    /** Blocking; only ever called on {@link #WORKER}. Never returns null. */
    private static String run(Context ctx, String raw) {
        String replaced = raw;
        try {
            final String mode = activeMode(ctx);
            final List<String> applied = new ArrayList<>();
            replaced = applyPairs(replacementPairs(ctx, mode), raw, applied);
            // The deterministic step must not restructure the text it feeds.
            if (replaced.trim().isEmpty() || countLines(replaced) != countLines(raw)) {
                return raw;
            }
            String out = CleanupNative.nativeClean(
                    replaced, CleanupModelStore.path(ctx), systemPrompt(ctx, mode, applied));
            String sane = sanitise(out, replaced, mode);
            return sane == null ? replaced : sane;
        } catch (Throwable t) {
            // Includes UnsatisfiedLinkError when libllmclean is absent for this
            // ABI, and the model failing to load deep inside the native call.
            Log.w(TAG, "cleanup unavailable; keeping the transcript as-is", t);
            return replaced;
        }
    }

    // --- Mode, instruction and replacements ----------------------------------

    private static String activeMode(Context ctx) {
        String id = readFile(new File(ctx.getFilesDir(), MODE_FILE)).trim();
        return MODE_ID.matcher(id).matches() ? id : DEFAULT_MODE;
    }

    private static String systemPrompt(Context ctx, String mode, List<String> applied) {
        StringBuilder sb = new StringBuilder(BASE_META_PROMPT);
        String instruction = readFile(new File(modeDir(ctx, mode), "instruction")).trim();
        if (!instruction.isEmpty()) {
            sb.append("\n\nMODO: ").append(instruction);
        }
        if (!applied.isEmpty()) {
            sb.append("\nNo alteres ni reviertas estas formas ya sustituidas: ")
                    .append(String.join(", ", applied));
        }
        return sb.toString();
    }

    private static File modeDir(Context ctx, String mode) {
        return new File(ctx.getFilesDir(), MODES_DIR + "/" + mode);
    }

    /** {@code origen => destino} per line; missing file means no replacements. */
    private static List<String[]> replacementPairs(Context ctx, String mode) {
        List<String[]> pairs = new ArrayList<>();
        for (String line : readFile(new File(modeDir(ctx, mode), "pairs.txt")).split("\n")) {
            String rule = line.trim();
            if (rule.isEmpty() || rule.startsWith("#")) continue;
            int arrow = rule.indexOf("=>");
            if (arrow <= 0) continue;
            String from = rule.substring(0, arrow).trim();
            String to = rule.substring(arrow + 2).trim();
            if (!from.isEmpty() && !to.isEmpty()) pairs.add(new String[]{from, to});
        }
        // Longest source first so "no mames" wins over "no".
        pairs.sort((a, b) -> b[0].length() - a[0].length());
        return pairs;
    }

    /**
     * One pass over {@code text}: whole words only, case-insensitive, longest
     * rule first, and replaced text is never re-scanned. Records the
     * destinations actually used in {@code applied}.
     */
    private static String applyPairs(List<String[]> pairs, String text, List<String> applied) {
        if (pairs.isEmpty()) return text;
        Map<String, String> byLower = new HashMap<>();
        StringBuilder alternatives = new StringBuilder();
        for (String[] pair : pairs) {
            String key = pair[0].toLowerCase(Locale.ROOT);
            if (byLower.containsKey(key)) continue;
            byLower.put(key, pair[1]);
            if (alternatives.length() > 0) alternatives.append('|');
            alternatives.append(Pattern.quote(pair[0]));
        }
        if (byLower.isEmpty()) return text;
        // \p{L}/\p{N} instead of \b so accented words still respect word limits.
        Pattern pattern = Pattern.compile(
                "(?<![\\p{L}\\p{N}_])(?:" + alternatives + ")(?![\\p{L}\\p{N}_])",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        Matcher m = pattern.matcher(text);
        StringBuffer out = new StringBuffer(text.length());
        while (m.find()) {
            String match = m.group();
            String dest = byLower.get(match.toLowerCase(Locale.ROOT));
            if (dest == null) continue;
            if (Character.isUpperCase(match.charAt(0))
                    && Character.isLowerCase(dest.charAt(0))) {
                dest = Character.toUpperCase(dest.charAt(0)) + dest.substring(1);
            }
            m.appendReplacement(out, Matcher.quoteReplacement(dest));
            String canonical = byLower.get(match.toLowerCase(Locale.ROOT));
            if (!applied.contains(canonical)) applied.add(canonical);
        }
        m.appendTail(out);
        return out.toString();
    }

    // --- Sanitising ----------------------------------------------------------

    /**
     * Cleans up what the model returned and rejects anything that does not look
     * like a rewrite of the input. Returns null when the caller must keep the
     * text it sent.
     */
    private static String sanitise(String out, String raw, String mode) {
        if (out == null) return null;
        // Fence lines carry an optional language tag (```text); drop the whole
        // line, then any stray fence, including one left unterminated at the end.
        String s = out.replaceAll("(?m)^\\s*```[^\\n]*$", "").replace("```", "").trim();
        boolean stripped = true;
        while (stripped) {
            stripped = false;
            for (String prefix : ROLE_PREFIXES) {
                if (s.regionMatches(true, 0, prefix, 0, prefix.length())) {
                    s = s.substring(prefix.length()).trim();
                    stripped = true;
                }
            }
        }
        s = stripQuotes(s);
        if (s.isEmpty()) return null;

        double ratio = (double) s.length() / Math.max(1, raw.trim().length());
        if (ratio < MIN_RATIO || ratio > MAX_RATIO) {
            Log.w(TAG, "cleanup output rejected: length ratio " + ratio);
            return null;
        }
        for (String prefix : META_PREFIXES) {
            if (s.regionMatches(true, 0, prefix, 0, prefix.length())) {
                Log.w(TAG, "cleanup output rejected: meta-commentary");
                return null;
            }
        }
        if (!keepsWords(s, raw, mode)) {
            Log.w(TAG, "cleanup output rejected: too little of the transcript left");
            return null;
        }
        return s;
    }

    private static String stripQuotes(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && isQuote(s.charAt(start))) start++;
        while (end > start && isQuote(s.charAt(end - 1))) end--;
        return s.substring(start, end).trim();
    }

    private static boolean isQuote(char c) {
        return c == '"' || c == '\'' || c == '“' || c == '”' || c == '‘' || c == '’'
                || c == '«' || c == '»' || c == '`';
    }

    /** Word overlap guard; skipped for the mode that translates on purpose. */
    private static boolean keepsWords(String out, String raw, String mode) {
        if (TOKEN_SAVER_MODE.equals(mode)) return true;
        List<String> rawWords = words(raw);
        List<String> shown = words(out);
        if (rawWords.isEmpty()) return true;
        int kept = 0;
        for (String word : rawWords) {
            if (shown.contains(word)) kept++;
        }
        return kept >= MIN_WORDS_KEPT * rawWords.size();
    }

    /** Lowercase words without diacritics: accents are what cleanup adds, so
     *  "que" and "qué" must count as the same word here. */
    private static List<String> words(String s) {
        List<String> words = new ArrayList<>();
        for (String word : s.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
            if (word.isEmpty()) continue;
            words.add(Normalizer.normalize(word, Normalizer.Form.NFD).replaceAll("\\p{M}", ""));
        }
        return words;
    }

    private static int countLines(String s) {
        int lines = 1;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\n') lines++;
        }
        return lines;
    }

    /** Marker/profile files: anything unreadable is simply absent. */
    private static String readFile(File file) {
        try {
            if (!file.isFile()) return "";
            return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }
}
