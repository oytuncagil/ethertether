// SPDX-FileCopyrightText: 2026 Oytun Cagil Koltuk
// SPDX-License-Identifier: Apache-2.0 OR GPL-3.0-or-later

package io.github.oytuncagil.ethertether.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BootMarkTest {
    @Test
    fun theBootCountDecidesWhenBothHaveOne() {
        assertTrue(BootMark(7, 1_000_000).sameBootAs(BootMark(7, 9_000_000)))
        assertFalse(BootMark(7, 1_000_000).sameBootAs(BootMark(8, 1_000_000)))
    }

    @Test
    fun withoutACountTheStartTimeDecidesWithinAMinute() {
        assertTrue("a corrected clock moves the start a little", BootMark(-1, 1_000_000).sameBootAs(BootMark(-1, 1_059_000)))
        assertTrue(BootMark(7, 1_000_000).sameBootAs(BootMark(-1, 959_000)))
        assertFalse(BootMark(-1, 1_000_000).sameBootAs(BootMark(-1, 1_061_000)))
        assertFalse(BootMark(-1, 1_000_000).sameBootAs(BootMark(7, 5_000_000)))
    }
}
