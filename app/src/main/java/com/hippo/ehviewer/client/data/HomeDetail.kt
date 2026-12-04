package com.hippo.ehviewer.client.data

import android.content.Context
import com.hippo.ehviewer.R

class HomeDetail {
    @JvmField
    var used: Long = 0L
    @JvmField
    var total: Long = 0L
    private var resetCost = 0L
    private var fromGalleryVisits = 0L
    private var fromTorrentCompletions = 0L
    private var fromArchiveDownloads = 0L
    private var fromHentaiAtHome = 0L
    private var currentModerationPower = 0L

    fun getResetCost(): String {
        return withGp(resetCost)
    }

    fun resetCost(): Long {
        return resetCost
    }


    fun setResetCost(resetCost: Long) {
        this.resetCost = resetCost
    }

    fun getFromGalleryVisits(): String {
        return withGp(fromGalleryVisits)
    }

    fun setFromGalleryVisits(fromGalleryVisits: Long) {
        this.fromGalleryVisits = fromGalleryVisits
    }

    fun getFromTorrentCompletions(): String {
        return withGp(fromTorrentCompletions)
    }

    fun setFromTorrentCompletions(fromTorrentCompletions: Long) {
        this.fromTorrentCompletions = fromTorrentCompletions
    }

    fun getFromArchiveDownloads(): String {
        return withGp(fromArchiveDownloads)
    }

    fun setFromArchiveDownloads(fromArchiveDownloads: Long) {
        this.fromArchiveDownloads = fromArchiveDownloads
    }

    fun getFromHentaiAtHome(): String {
        return withGp(fromHentaiAtHome)
    }

    fun setFromHentaiAtHome(fromHentaiAtHome: Long) {
        this.fromHentaiAtHome = fromHentaiAtHome
    }

    fun getCurrentModerationPower(): String {
        return currentModerationPower.toString()
    }

    fun setCurrentModerationPower(currentModerationPower: Long) {
        this.currentModerationPower = currentModerationPower
    }

    fun getImageLimits(context: Context): String {
        if (total == 0L) {
            return context.getString(R.string.ip_base_limits)
        }
        return "$used/$total"
    }

    fun getCountGP(context: Context?): String {
        val count: Long =
            fromArchiveDownloads + fromGalleryVisits + fromHentaiAtHome + fromTorrentCompletions
        return "$count Gp"
    }

    private fun withGp(l: Long): String {
        return "$l Gp"
    }
}
