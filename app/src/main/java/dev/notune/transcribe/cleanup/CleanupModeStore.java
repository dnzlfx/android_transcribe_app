package dev.notune.transcribe.cleanup;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import dev.notune.transcribe.R;

/**
 * Cleanup modes: one directory per mode under {@code filesDir/cleanup/modes},
 * using the same marker-file mechanism as {@link CleanupModelStore}:
 *   - {@code builtin}: present file on the four reserved modes only.
 *   - {@code name}: display name (user modes; built-ins localize theirs).
 *   - {@code instruction}: extra instruction for the cleanup prompt; absent
 *     for {@code base}, which runs with the pipeline's meta-prompt only.
 *   - {@code pairs.txt}: replacement rules, one {@code source => target} per
 *     line; a line whose trimmed text starts with {@code #} is a comment.
 * The active mode is the marker file {@code cleanup_mode} in filesDir.
 */
public final class CleanupModeStore {
    private static final String TAG = "CleanupModeStore";
    private static final String ROOT = "cleanup/modes";
    private static final String ACTIVE_FILE = "cleanup_mode";
    private static final String BASE = "base";
    private static final String PAIRS = "pairs.txt";

    /** Reserved ids, in the order the picker shows them. */
    private static final String[] BUILTINS = {BASE, "formal", "casual", "token_saver"};
    private static final List<String> BUILTIN_IDS = Arrays.asList(BUILTINS);
    private static final int[] BUILTIN_NAMES = {
            R.string.cleanup_mode_base, R.string.cleanup_mode_formal,
            R.string.cleanup_mode_casual, R.string.cleanup_mode_token_saver};
    /** Prompt text, deliberately not translated: the model reads it as-is. */
    private static final String[] BUILTIN_INSTRUCTIONS = {
            "",
            "Registro formal. Restituye la acentuación completa y correcta (diacríticos donde la norma los exige) y elimina los coloquialismos; conserva el contenido íntegro, no resumas ni traduzcas.",
            "Registro casual. Usa acentuación normal (sólo diacríticos obligatorios, sin hipercorrección) y conserva los coloquialismos del hablante.",
            "Comprime al mínimo: elimina toda redundancia y traduce al inglés. Salida densa, sin meta-comentario.",
    };

    private CleanupModeStore() {}

    /** The tree {@link #ensureBuiltins} writes: {@code filesDir/cleanup/modes}. */
    public static File root(Context ctx) {
        return new File(ctx.getFilesDir(), ROOT);
    }

    /** Creates the four built-in modes. Idempotent; never touches pairs.txt. */
    public static void ensureBuiltins(Context ctx) {
        for (int i = 0; i < BUILTINS.length; i++) {
            File dir = dir(ctx, BUILTINS[i]);
            if (!dir.isDirectory() && !dir.mkdirs()) {
                Log.w(TAG, "Cannot create mode dir " + dir);
                continue;
            }
            try {
                new File(dir, "builtin").createNewFile();
            } catch (IOException e) {
                Log.e(TAG, "Failed to write builtin marker", e);
            }
            CleanupModelStore.write(ctx, path(BUILTINS[i], "name"),
                    ctx.getString(BUILTIN_NAMES[i]));
            CleanupModelStore.write(ctx, path(BUILTINS[i], "instruction"),
                    BUILTIN_INSTRUCTIONS[i]);
        }
    }

    /** Built-ins first in their fixed order, then user ids alphabetically. */
    public static List<String> ids(Context ctx) {
        ensureBuiltins(ctx);
        List<String> ids = new ArrayList<>(BUILTIN_IDS);
        File[] dirs = root(ctx).listFiles(File::isDirectory);
        if (dirs != null) {
            List<String> user = new ArrayList<>();
            for (File d : dirs) {
                if (valid(d.getName()) && !isBuiltin(d.getName())) user.add(d.getName());
            }
            Collections.sort(user);
            ids.addAll(user);
        }
        return ids;
    }

    public static boolean isBuiltin(String id) {
        return BUILTIN_IDS.contains(id);
    }

    public static String name(Context ctx, String id) {
        int builtin = BUILTIN_IDS.indexOf(id);
        return builtin >= 0
                ? ctx.getString(BUILTIN_NAMES[builtin])
                : CleanupModelStore.read(ctx, path(id, "name"));
    }

    public static String instruction(Context ctx, String id) {
        return CleanupModelStore.read(ctx, path(id, "instruction"));
    }

    public static boolean create(Context ctx, String id, String name, String instruction) {
        if (!valid(id) || isBuiltin(id) || dir(ctx, id).exists()) return false;
        if (name == null || name.trim().isEmpty()) return false;
        if (instruction == null || instruction.trim().isEmpty()) return false;
        if (!dir(ctx, id).mkdirs()) return false;
        CleanupModelStore.write(ctx, path(id, "name"), name.trim());
        CleanupModelStore.write(ctx, path(id, "instruction"), instruction.trim());
        return true;
    }

    /** Built-in instructions are fixed; only user modes can be rewritten. */
    public static boolean setInstruction(Context ctx, String id, String instruction) {
        if (!valid(id) || isBuiltin(id) || !dir(ctx, id).isDirectory() || instruction == null) {
            return false;
        }
        CleanupModelStore.write(ctx, path(id, "instruction"), instruction.trim());
        return true;
    }

    public static boolean delete(Context ctx, String id) {
        if (!valid(id) || isBuiltin(id)) return false;
        File dir = dir(ctx, id);
        return dir.isDirectory() && deleteRecursively(dir);
    }

    public static String active(Context ctx) {
        String id = CleanupModelStore.read(ctx, ACTIVE_FILE);
        return ids(ctx).contains(id) ? id : BASE;
    }

    public static void setActive(Context ctx, String id) {
        if (!ids(ctx).contains(id)) return;
        CleanupModelStore.write(ctx, ACTIVE_FILE, id);
    }

    /** Parsed {@code pairs.txt}; empty when the mode has no rules. */
    public static List<String[]> pairs(Context ctx, String id) {
        List<String[]> rules = new ArrayList<>();
        if (!valid(id) || !dir(ctx, id).isDirectory()) return rules;
        for (String line : CleanupModelStore.read(ctx, path(id, PAIRS)).split("\n")) {
            String rule = line.trim();
            if (rule.isEmpty() || rule.startsWith("#")) continue;
            String[] pair = parsePair(rule);
            if (pair != null) rules.add(pair);
        }
        return rules;
    }

    /**
     * One {@code source => target} rule, split on the first {@code =>}; null
     * when the rule has no arrow or either side is empty.
     */
    public static String[] parsePair(String line) {
        int arrow = line.indexOf("=>");
        if (arrow < 0) return null;
        String from = line.substring(0, arrow).trim();
        String to = line.substring(arrow + 2).trim();
        return from.isEmpty() || to.isEmpty() ? null : new String[]{from, to};
    }

    /** Rewrites {@code pairs.txt}; an empty list removes the file. */
    public static boolean setPairs(Context ctx, String id, List<String[]> rules) {
        if (!valid(id) || !dir(ctx, id).isDirectory()) return false;
        StringBuilder text = new StringBuilder();
        if (rules != null) {
            for (String[] rule : rules) {
                if (rule == null || rule.length < 2) continue;
                String from = rule[0] == null ? "" : rule[0].trim();
                String to = rule[1] == null ? "" : rule[1].trim();
                if (from.isEmpty() || to.isEmpty()) continue;
                text.append(from).append(" => ").append(to).append('\n');
            }
        }
        CleanupModelStore.write(ctx, path(id, PAIRS), text.toString());
        return true;
    }

    private static boolean valid(String id) {
        return id != null && id.matches("[a-z0-9_]{1,32}");
    }

    private static File dir(Context ctx, String id) {
        return new File(root(ctx), id);
    }

    /** Path relative to filesDir, for the shared marker-file helpers. */
    private static String path(String id, String name) {
        return ROOT + "/" + id + "/" + name;
    }

    private static boolean deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        return file.delete();
    }
}
