package com.ahmed.mdbridge

/**
 * Off-device JVM test for [InputCommands] — the pure command builder behind
 * [RootInputBridge]. The security contract under test: command strings are
 * built ONLY from validated integers, so nothing a caller passes can ever
 * become shell syntax.
 *
 * Run locally (no Android SDK needed):
 *   kotlinc ../app/src/main/java/com/ahmed/mdbridge/RootInputBridge.kt \
 *           ../app/src/main/java/com/ahmed/mdbridge/Safety.kt \
 *           InputCommandsTest.kt -include-runtime -d test.jar
 *   java -jar test.jar
 * (Safety.kt is compiled in only because RootInputBridge references Log;
 * XposedBridge calls are never executed by these tests.)
 */
fun main() {
    var passed = 0
    fun check(name: String, block: () -> Unit) {
        block()
        passed++
        println("PASS: $name")
    }
    fun expectIllegal(name: String, block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        check(name) { assert(threw) { "expected IllegalArgumentException" } }
    }

    check("tap builds exact command") {
        assert(InputCommands.tap(100, 200) == "input tap 100 200")
    }
    check("swipe builds exact command") {
        assert(InputCommands.swipe(1, 2, 3, 4, 300) == "input swipe 1 2 3 4 300")
    }
    check("keyEvent builds exact command") {
        assert(InputCommands.keyEvent(26) == "input keyevent 26")
    }
    check("boundary values accepted") {
        InputCommands.tap(0, 0)
        InputCommands.swipe(0, 0, 20_000, 20_000, 60_000)
        InputCommands.keyEvent(0)
    }
    expectIllegal("negative coordinate rejected") { InputCommands.tap(-1, 5) }
    expectIllegal("oversized coordinate rejected") { InputCommands.tap(20_001, 5) }
    expectIllegal("negative duration rejected") { InputCommands.swipe(0, 0, 1, 1, -1) }
    expectIllegal("oversized keycode rejected") { InputCommands.keyEvent(1_001) }

    println("ALL $passed TESTS PASSED")
}
