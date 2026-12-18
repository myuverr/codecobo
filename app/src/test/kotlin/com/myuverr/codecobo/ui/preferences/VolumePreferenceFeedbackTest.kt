// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.preferences

import com.myuverr.codecobo.platform.AbsoluteVolumeControl.Notice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VolumePreferenceFeedbackTest {
    @Test fun `a new switch operation clears the old notice and rejects its late result`() {
        val shown = mutableListOf<Notice?>()
        val feedback = VolumePreferenceFeedback { shown += it }
        val closing = feedback.begin()
        closing(Notice.STORAGE_FAILED)

        val opening = feedback.begin()
        assertNull(feedback.notice)
        opening(Notice.NOT_APPLIED)
        closing(Notice.STORAGE_FAILED)
        assertEquals(Notice.NOT_APPLIED, feedback.notice)
        assertEquals(listOf(null, Notice.STORAGE_FAILED, null, Notice.NOT_APPLIED), shown)
    }
}
