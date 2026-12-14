package dev.notune.transcribe;

/**
 * Tracks the dictation phases independently of the engine's status strings.
 * The visual "processing" state must survive {@code Ready} from stage 1 until
 * the final text is actually inserted (or the attempt fails).
 */
public final class DictationStages {

    public enum Phase { IDLE, LISTENING, STT, CLEANUP, DONE }

    private Phase phase = Phase.IDLE;

    public synchronized void recordingStarted() {
        phase = Phase.LISTENING;
    }

    public synchronized void recordingStopped() {
        if (phase == Phase.LISTENING || phase == Phase.IDLE) phase = Phase.STT;
    }

    public synchronized void stage1Done() {
        if (phase == Phase.STT) phase = Phase.CLEANUP;
    }

    public synchronized void stage2Started() {
        if (phase != Phase.DONE) phase = Phase.CLEANUP;
    }

    public synchronized void committed() {
        phase = Phase.DONE;
    }

    public synchronized void failed() {
        phase = Phase.DONE;
    }

    public synchronized boolean busy() {
        return phase == Phase.LISTENING || phase == Phase.STT || phase == Phase.CLEANUP;
    }

    public synchronized boolean cleaningUp() {
        return phase == Phase.CLEANUP;
    }

    public synchronized Phase phase() {
        return phase;
    }

    /** Returns to IDLE so a finished (or abandoned) attempt never leaves the UI stuck. */
    public synchronized void reset() {
        phase = Phase.IDLE;
    }
}
