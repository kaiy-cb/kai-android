package com.mobileagent.tools.shell

import org.junit.Test

class RiskDiag7Test {
    @Test
    fun diag() {
        val tick = 96.toChar().toString()
        println("DIAG7 tickCode=" + tick[0].code)
        val a = "ls " + tick + "pwd" + tick
        println("DIAG7 a=[" + a + "] codes=" + a.map { it.code } + " level=" + CommandRisk.assess(a).level)
        val b = "echo hello"
        println("DIAG7 b level=" + CommandRisk.assess(b).level)
    }
}
