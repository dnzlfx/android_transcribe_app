#!/usr/bin/env bash
set -e
cd "$(dirname "$0")/../.."
rm -rf out
mkdir -p out
javac -d out $(find tools/cleanup-harness -name '*.java') app/src/main/java/dev/notune/transcribe/cleanup/CleanupPipeline.java app/src/main/java/dev/notune/transcribe/DictationStages.java app/src/main/java/dev/notune/transcribe/RecordTap.java
java -cp out DictationHarness
java -cp out TapHarness
