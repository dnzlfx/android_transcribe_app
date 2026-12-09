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
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
 * raw transcript and goes idle; only then does this class clean it up, and the
 * caller publishes the result.
 *
 * <p>Sequence per call, off the UI thread: collapse accidental repetitions and
 * isolated filler words deterministically (always, even with no model), apply
 * the active mode's word replacements, compose the system prompt, call
 * {@link CleanupNative#nativeClean} under a hard 20 s timeout, then check that
 * the model kept the language and the words before accepting its output. Every
 * failure path (timeout, exception, missing library, rejected output) falls
 * back to the deterministic text, so a dictation is never lost and never
 * delivered empty.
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
            + "cambies el vocabulario ni el tono. "
            + "Devuelve el texto en el mismo idioma de la entrada. No traduzcas, no resumas, no "
            + "cambies el registro. Sólo elimina muletillas y repeticiones accidentales.";

    private static final long TIMEOUT_SECONDS = 20;
    private static final double MIN_RATIO = 0.4;
    private static final double MAX_RATIO = 2.5;
    /**
     * Minimum share of CONTENT words that must survive. The denominator is the
     * deterministic text (after collapse/fillers), not the raw transcript:
     * counting against the raw text punishes the intended removal of repeated
     * words and fillers and falls back to the very text the user wants fixed.
     */
    private static final double MIN_CONTENT_KEPT = 0.6;
    /** Minimum share of the input's distinct stopwords that the output must keep. */
    private static final double MIN_STOPWORD_OVERLAP = 0.6;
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

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}\\p{M}'’]+");

    /** Only these are filler words when they form a whole, isolated segment. */
    private static final String[] FILLER_PHRASES = {
            "este", "eh", "em", "mmm", "um", "uh", "o sea", "pues", "bueno",
            "um", "uh", "like", "you know"};

    private static final String STOPWORDS_ES =
            "de la que el en y a los se del las un por con no una su para es al lo como más "
            + "pero sus le ya o este sí muy todo esta cuando hay sin sobre también me mi tu "
            + "te nos yo él ella son está están era fue he ha han había estas estás eso eso "
            + "mismo otro otra otros otras";
    private static final String STOPWORDS_EN =
            "the of and to in is it you that he was for on are with as at be this have or "
            + "from one had by word but not what all were we when your can said there each "
            + "which she do how their if will up other about out many then them these so some "
            + "her would make like into him time has look two more write go see number way "
            + "could people my than first water been call who oil its now find long down day "
            + "did get come made may part";

    private static final Set<String> STOPWORDS = stopwords();
    private static final Set<String> FILLERS = fillers();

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
     * Runs stage 2 and hands the text to {@code sink} on the main thread.
     * Collapse/fillers always run; only the native model is gated on being
     * enabled and present. Nothing is ever delivered empty.
     */
    public static void cleanAsync(Context ctx, String raw, Consumer<String> sink) {
        final Context app = ctx.getApplicationContext();
        final String basis = raw == null ? "" : deterministic(raw);
        final boolean enabled = CleanupModelStore.isEnabled(app);
        final boolean hasModel = CleanupModelStore.exists(app);
        if (raw == null || raw.trim().isEmpty()) {
            logRoute("empty", "raw");
            deliver(sink, raw);
            return;
        }
        if (!enabled || !hasModel) {
            logRoute(!enabled ? "disabled" : "no_model", "basis");
            deliver(sink, basis);
            return;
        }
        final Future<String> future = WORKER.submit(() -> run(app, basis));
        WATCHDOG.execute(() -> {
            String out;
            try {
                out = future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                Log.w(TAG, "cleanup timed out after " + TIMEOUT_SECONDS + " s; using raw text");
                out = basis;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                out = basis;
            } catch (ExecutionException e) {
                Log.w(TAG, "cleanup failed; using raw text", e.getCause());
                out = basis;
            }
            // One line per call: the deciding gate and what the caller receives.
            logRoute("clean", out.equals(basis) ? "basis (fallback)" : "model/pairs");
            deliver(sink, out);
        });
    }

    /** One line per cleanAsync call, readable in logcat for both services. */
    private static void logRoute(String gate, String delivery) {
        Log.i(TAG, "cleanup route: gate=" + gate + " delivery=" + delivery);
    }

    private static void deliver(Consumer<String> sink, String text) {
        MAIN.post(() -> sink.accept(text));
    }

    /** Blocking; only ever called on {@link #WORKER}. Never returns null. */
    private static String run(Context ctx, String basis) {
        String replaced = basis;
        try {
            final String mode = activeMode(ctx);
            final List<String> applied = new ArrayList<>();
            replaced = applyPairs(replacementPairs(ctx, mode), basis, applied);
            // The deterministic step must not restructure the text it feeds.
            if (replaced.trim().isEmpty() || countLines(replaced) != countLines(basis)) {
                return basis;
            }
            String out = CleanupNative.nativeClean(
                    replaced, CleanupModelStore.path(ctx), systemPrompt(ctx, mode, applied));
            // Ratios and word/language checks compare against `basis`: the
            // deterministic text is the thing the model was asked to rewrite.
            String sane = sanitise(out, basis, mode);
            return sane == null ? replaced : sane;
        } catch (Throwable t) {
            // Includes UnsatisfiedLinkError when libllmclean is absent for this
            // ABI, and the model failing to load deep inside the native call.
            Log.w(TAG, "cleanup unavailable; keeping the transcript as-is", t);
            return replaced;
        }
    }

    // --- Deterministic collapse (runs with or without a model) ---------------

    /** Repeated words/phrases first, then isolated fillers; never crosses a clause. */
    private static String deterministic(String raw) {
        String collapsed = collapse(raw);
        if (!hasWord(collapsed)) return raw;
        String unfilled = stripFillers(collapsed);
        return hasWord(unfilled) ? unfilled : collapsed;
    }

    private static boolean hasWord(String s) {
        return WORD.matcher(s).find();
    }

    private static final class Span {
        final int start;
        final int end;
        final String folded;

        Span(String text, int start, int end) {
            this.start = start;
            this.end = end;
            this.folded = fold(text.substring(start, end));
        }
    }

    /**
     * One linear pass over the words. A repeat unit (1-4 words, 1-4 segments)
     * that occurs again immediately is dropped together with the separators in
     * front of it; the separator kept is the one in front of the next word.
     */
    private static String collapse(String text) {
        Matcher m = WORD.matcher(text);
        List<Span> spans = new ArrayList<>();
        while (m.find()) spans.add(new Span(text, m.start(), m.end()));
        if (spans.size() < 2) return text;

        StringBuilder sb = new StringBuilder(text.length());
        int lastKept = -1;
        for (int i = 0; i < spans.size();) {
            int repeated = repeatLength(text, spans, i);
            if (repeated > 0) {
                i += repeated;
                continue;
            }
            Span cur = spans.get(i);
            if (lastKept < 0) sb.append(text, 0, cur.start);
            else sb.append(text, spans.get(i - 1).end, cur.start);
            sb.append(text, cur.start, cur.end);
            lastKept = i;
            i++;
        }
        // Only the text after the last original word (punctuation) survives;
        // skipped words must not be reintroduced here.
        if (lastKept >= 0) sb.append(text, spans.get(spans.size() - 1).end, text.length());
        String out = sb.toString();
        return out.trim().isEmpty() ? text : out;
    }

    /** Length of the repeat starting at {@code i}, or 0; at most a 4-word lookback. */
    private static int repeatLength(String text, List<Span> spans, int i) {
        for (int len = 4; len >= 1; len--) {
            if (i - len < 0 || i + len > spans.size()) continue;
            // Between the two occurrences: only spaces/commas, never a clause end.
            if (!softGap(text, spans.get(i - 1).end, spans.get(i).start, true)) continue;
            boolean same = true;
            int segments = 1;
            for (int k = 0; k < len && same; k++) {
                same = spans.get(i - len + k).folded.equals(spans.get(i + k).folded);
                if (k > 0) {
                    if (!softGap(text, spans.get(i + k - 1).end, spans.get(i + k).start, false)) {
                        same = false;
                        break;
                    }
                    segments += countSeparators(text, spans.get(i + k - 1).end,
                            spans.get(i + k).start);
                }
            }
            if (!same || segments > 4) continue;
            for (int k = i - len + 1; k < i - 1; k++) {
                if (!softGap(text, spans.get(k).end, spans.get(k + 1).start, false)) {
                    same = false;
                    break;
                }
            }
            if (same) return len;
        }
        return 0;
    }

    private static boolean softGap(String text, int from, int to, boolean boundary) {
        for (int i = from; i < to; i++) {
            char c = text.charAt(i);
            if (c == '.' || c == '!' || c == '?' || c == '…' || c == '\n') return false;
            boolean allowed = boundary ? (c == ' ' || c == '\t' || c == ',')
                    : (c == ' ' || c == '\t' || c == ',' || c == ';' || c == ':');
            if (!allowed) return false;
        }
        return true;
    }

    private static int countSeparators(String text, int from, int to) {
        int n = 0;
        for (int i = from; i < to; i++) {
            char c = text.charAt(i);
            if (c == ',' || c == ';' || c == ':') n++;
        }
        return n;
    }

    /**
     * One linear pass over comma/semicolon/colon segments. A whole segment
     * equal to a filler and isolated by punctuation is removed with the comma
     * in front of it; the closing punctuation is kept.
     */
    private static String stripFillers(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        int cursor = 0;
        int start = 0;
        boolean removed = false;
        for (int i = 0; i <= text.length(); i++) {
            char c = i < text.length() ? text.charAt(i) : '\0';
            if (i < text.length() && !isSegmentEnd(c)) continue;
            String segment = text.substring(start, i).trim();
            if (FILLERS.contains(fold(segment)) && isolated(text, start, i, c)) {
                boolean hadLeadingSeparator = start > 0 && isSoftSeparator(text.charAt(start - 1));
                int from = hadLeadingSeparator ? start - 1 : start;
                sb.append(text, cursor, from);
                // A filler at the start/end of the text takes its trailing
                // separator with it, so no dangling comma is left behind.
                cursor = i;
                if (!hadLeadingSeparator && isSoftSeparator(c)) cursor = i + 1;
                removed = true;
            }
            start = i + 1;
        }
        sb.append(text, cursor, text.length());
        String result = normalize(sb.toString());
        if (removed) {
            result = result.replaceAll("^[,;:]+\\s*", "").replaceAll("\\s*[,;:]+$", "");
        }
        return result;
    }

    private static boolean isSegmentEnd(char c) {
        return c == ',' || c == ';' || c == ':' || c == '.' || c == '!'
                || c == '?' || c == '…' || c == '\n';
    }

    private static boolean isSoftSeparator(char c) {
        return c == ',' || c == ';' || c == ':';
    }

    private static boolean isolated(String text, int start, int end, char endChar) {
        if (start > 0 && !isSoftSeparator(text.charAt(start - 1))) return false;
        return end == text.length() || endChar == ',' || endChar == ';' || endChar == ':'
                || endChar == '.';
    }

    private static String normalize(String s) {
        String r = s.replaceAll("\\s+([.,;:!?…])", "$1");
        for (int i = 0; i < 3; i++) {
            r = r.replaceAll("([,;:])\\s*([,;:])", "$1");
            r = r.replaceAll(",\\s*\\.", ".");
        }
        return r.replaceAll(" {2,}", " ").trim();
    }

    private static String fold(String s) {
        String lower = s.toLowerCase(Locale.ROOT);
        return Normalizer.normalize(lower, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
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
     * like a rewrite of the deterministic input. Returns null when the caller
     * must keep the text it sent.
     */
    private static String sanitise(String out, String basis, String mode) {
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

        if (!sameLanguage(basis, s, mode)) {
            Log.w(TAG, "cleanup output rejected: language mismatch (script or stopwords)");
            return null;
        }
        double ratio = (double) s.length() / Math.max(1, basis.trim().length());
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
        if (!keepsWords(s, basis, mode)) {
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

    /** Content-word overlap guard; skipped for the mode that translates on purpose. */
    private static boolean keepsWords(String out, String basis, String mode) {
        if (TOKEN_SAVER_MODE.equals(mode)) return true;
        Set<String> content = new LinkedHashSet<>();
        for (String word : words(basis)) {
            if (word.length() <= 1 || STOPWORDS.contains(word) || FILLERS.contains(word)) continue;
            content.add(word);
        }
        if (content.isEmpty()) return true;
        Set<String> shown = new HashSet<>(words(out));
        int kept = 0;
        for (String word : content) {
            if (shown.contains(word)) kept++;
        }
        return kept >= MIN_CONTENT_KEPT * content.size();
    }

    /**
     * Script + stopword guard, applied after the native call. Skipped for
     * token_saver (it translates on purpose) and for short/uninformative input.
     */
    private static boolean sameLanguage(String basis, String out, String mode) {
        if (TOKEN_SAVER_MODE.equals(mode)) return true;
        List<String> baseWords = words(basis);
        if (baseWords.size() < 3) return true;
        Set<String> baseStop = new HashSet<>();
        for (String word : baseWords) {
            if (STOPWORDS.contains(word)) baseStop.add(word);
        }
        if (baseStop.size() < 2) return true;

        Script in = dominantScript(basis);
        Script result = dominantScript(out);
        if (in == Script.LATIN && result != null && result != Script.LATIN) return false;
        if (in != null && result != null && in != Script.LATIN && in != result) return false;

        Set<String> shown = new HashSet<>(words(out));
        int kept = 0;
        for (String word : baseStop) {
            if (shown.contains(word)) kept++;
        }
        return kept >= MIN_STOPWORD_OVERLAP * baseStop.size();
    }

    private enum Script { LATIN, CYRILLIC, GREEK, ARABIC, HEBREW, CJK, HANGUL, OTHER }

    private static Script scriptOf(char c) {
        if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '\u00C0' && c <= '\u024F') || (c >= '\u1E00' && c <= '\u1EFF')) {
            return Script.LATIN;
        }
        if ((c >= '\u0400' && c <= '\u04FF') || (c >= '\u0500' && c <= '\u052F')) {
            return Script.CYRILLIC;
        }
        if ((c >= '\u0370' && c <= '\u03FF') || (c >= '\u1F00' && c <= '\u1FFF')) {
            return Script.GREEK;
        }
        if ((c >= '\u0600' && c <= '\u06FF') || (c >= '\u0750' && c <= '\u077F')) {
            return Script.ARABIC;
        }
        if (c >= '\u0590' && c <= '\u05FF') return Script.HEBREW;
        if ((c >= '\u3040' && c <= '\u30FF') || (c >= '\u3400' && c <= '\u4DBF')
                || (c >= '\u4E00' && c <= '\u9FFF') || (c >= '\uF900' && c <= '\uFAFF')) {
            return Script.CJK;
        }
        if (c >= '\uAC00' && c <= '\uD7AF') return Script.HANGUL;
        return Script.OTHER;
    }

    private static Script dominantScript(String s) {
        int[] counts = new int[Script.values().length];
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetter(c)) counts[scriptOf(c).ordinal()]++;
        }
        int best = 0;
        int index = -1;
        for (int i = 0; i < counts.length; i++) {
            if (counts[i] > best) {
                best = counts[i];
                index = i;
            }
        }
        return index < 0 ? null : Script.values()[index];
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

    private static Set<String> stopwords() {
        Set<String> all = new HashSet<>();
        all.addAll(Arrays.asList(STOPWORDS_ES.split(" ")));
        all.addAll(Arrays.asList(STOPWORDS_EN.split(" ")));
        return all;
    }

    private static Set<String> fillers() {
        Set<String> all = new HashSet<>();
        for (String phrase : FILLER_PHRASES) all.add(fold(phrase));
        return all;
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
