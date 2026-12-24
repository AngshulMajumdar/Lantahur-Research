set -eu
lib="$GRADLE_HOME/lib"
out="$PWD/build/mobile"
src="$PWD/app/src/main/java/dev/lantahur/lab"
mkdir -p "$out"
javac -d "$out" "$src/GemmaTransfer.java" checks/setup/TransferTest.java
java -cp "$out" dev.lantahur.lab.TransferTest
java -XX:ActiveProcessorCount=3 -cp "$lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -nowarn -no-stdlib -no-reflect -jvm-target 17 -cp "$out:$lib/kotlin-stdlib-2.3.0.jar" -d "$out" "$src/ModelJob.kt" mobile/tests/*.kt
java -cp "$lib/*:$out" dev.lantahur.lab.TestKt
