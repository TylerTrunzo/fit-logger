package com.fitlogger.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SocketOrderTest {
    @Test
    fun socketOrderPutsLastFirst() {
        assertEquals(listOf(SocketMethod.INSECURE, SocketMethod.SECURE, SocketMethod.CHANNEL1), socketOrder(SocketMethod.INSECURE))
        assertEquals(listOf(SocketMethod.CHANNEL1, SocketMethod.SECURE, SocketMethod.INSECURE), socketOrder(SocketMethod.CHANNEL1))
        assertEquals(listOf(SocketMethod.SECURE, SocketMethod.INSECURE, SocketMethod.CHANNEL1), socketOrder(SocketMethod.SECURE))
    }

    @Test
    fun socketOrderDefault() {
        assertEquals(listOf(SocketMethod.SECURE, SocketMethod.INSECURE, SocketMethod.CHANNEL1), socketOrder(null))
    }
}
