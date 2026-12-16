package com.hippo.ehviewer.client

import com.hippo.ehviewer.client.data.GalleryInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EhUtilsTitleTest {
    @Test
    fun matchesTitleSubstringsIgnoringCase() {
        val info = GalleryInfo().apply { title = "AbcDe" }

        assertTrue(EhUtils.judgeSuitableTitle(info, "ABCDE"))
        assertTrue(EhUtils.judgeSuitableTitle(info, "abcde"))
        assertTrue(EhUtils.judgeSuitableTitle(info, "BCD"))
        assertFalse(EhUtils.judgeSuitableTitle(info, "XYZ"))
    }

    @Test
    fun matchesJapaneseTitleIndependently() {
        val info = GalleryInfo().apply {
            title = "Example"
            titleJpn = "例題 AbcDe"
        }

        assertTrue(EhUtils.judgeSuitableTitle(info, "例題 abc"))
        assertFalse(EhUtils.judgeSuitableTitle(info, "deex"))
    }

    @Test
    fun doesNotMatchMissingTitleAsText() {
        val info = GalleryInfo().apply { titleJpn = "例題" }

        assertFalse(EhUtils.judgeSuitableTitle(info, "NULL"))
    }
}
