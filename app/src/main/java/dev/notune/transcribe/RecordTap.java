package dev.notune.transcribe;

/**
 * Single source of truth for what a tap on the record button means.
 * Stop is an unconditional command: it is never gated on the phase, on the
 * button's enabled state, or on a model being present.
 */
public final class RecordTap {

    public enum Action { STOP, UNSTICK, NEED_PERMISSION, NO_MODEL, START }

    private RecordTap() {
    }

    public static Action decide(boolean recording, DictationStages.Phase phase,
                                boolean micGranted, boolean hasModel) {
        if (recording) return Action.STOP;                              // always wins
        if (phase != DictationStages.Phase.IDLE) return Action.UNSTICK; // stale phase → unstick
        if (!micGranted) return Action.NEED_PERMISSION;
        if (!hasModel) return Action.NO_MODEL;
        return Action.START;
    }
}
