package com.acme;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class UtilTest {
    @Test
    void name() { assertEquals("world", Util.name()); }
}
