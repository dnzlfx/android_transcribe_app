#!/usr/bin/env bash
# Static guard: the stop tap must never be gated again, and every termination
# path must reset the dictation phase.
set -u
cd "$(dirname "$0")/../.."

ime=app/src/main/java/dev/notune/transcribe/RustInputMethodService.java
vrs=app/src/main/java/dev/notune/transcribe/VoiceRecognitionService.java
stages=app/src/main/java/dev/notune/transcribe/DictationStages.java
pass=0
fail=0

absent() {
    if grep -Fq -- "$2" "$3"; then
        echo "FAIL $1 forbidden pattern in $3: $2"
        fail=$((fail + 1))
    else
        echo "PASS $1 absent in $3: $2"
        pass=$((pass + 1))
    fi
}

present() {
    if grep -Eq "$2" "$3"; then
        echo "PASS $1 present in $3: $2"
        pass=$((pass + 1))
    else
        echo "FAIL $1 missing in $3: $2"
        fail=$((fail + 1))
    fi
}

absent no-enabled-gate 'recordContainer.isEnabled()' "$ime"
absent no-disabled-button 'recordContainer.setEnabled(false)' "$ime"
present ime-reset 'stages[.]reset[(][)]' "$ime"
present service-reset 'stages[.]reset[(][)]' "$vrs"
present stages-reset-decl 'void[[:space:]]+reset[[:space:]]*[(][)]' "$stages"

echo "RESULT $pass pass / $fail fail"
[ "$fail" -eq 0 ]
