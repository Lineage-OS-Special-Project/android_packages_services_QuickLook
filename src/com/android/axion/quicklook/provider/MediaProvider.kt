/*
 * Copyright (C) 2025 AxionOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.axion.quicklook.provider

import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.text.TextUtils
import android.util.Log
import com.android.axion.quicklook.QuickLookTarget
import com.android.axion.quicklook.R
import com.android.axion.quicklook.util.SettingsHelper
import java.util.concurrent.TimeUnit

class MediaProvider(context: Context, workerHandler: Handler) :
    QuickLookProvider(context, workerHandler) {

    @Volatile private var currentTarget: QuickLookTarget? = null
    private var pauseTime = 0L

    // LOSP native Media
    private val sessions by lazy { context.getSystemService(MediaSessionManager::class.java) }
    private var listening = false
    private var controllers = emptyList<MediaController>()
    private val listener = MediaSessionManager.OnActiveSessionsChangedListener {
        if (listening) replaceSessions(it.orEmpty())
    }
    private val changes = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = publishMedia()
        override fun onPlaybackStateChanged(state: PlaybackState?) = publishMedia()
        override fun onSessionDestroyed() {
            if (listening) replaceSessions(sessions?.getActiveSessions(null).orEmpty())
        }
    }

    private fun replaceSessions(next: List<MediaController>) {
        controllers.forEach { it.unregisterCallback(changes) }
        controllers = next.toList()
        controllers.forEach { it.registerCallback(changes, workerHandler) }
        if (listening) publishMedia()
    }

    private fun publishMedia() {
        if (!listening) return
        val candidates = controllers.filter {
            it.playbackState?.state in listOf(PlaybackState.STATE_PLAYING, PlaybackState.STATE_PAUSED) &&
                !it.metadata?.description?.title.isNullOrBlank()
        }
        val active = candidates.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        } ?: candidates.firstOrNull()
        val metadata = active?.metadata
        updateFromState(Bundle().apply {
            putString("track", metadata?.description?.title?.toString().orEmpty())
            putString("artist", metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?: metadata?.description?.subtitle?.toString().orEmpty())
            putString("album", metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty())
            putString("packageName", active?.packageName.orEmpty())
            putBoolean("isPlaying", active?.playbackState?.state == PlaybackState.STATE_PLAYING)
        })
    }

    override val providerType
        get() = QuickLookTarget.TYPE_MEDIA

    override val settingsKey
        get() = SettingsHelper.KEY_MEDIA

    override val priority
        get() = 250

    override fun getTargets(): List<QuickLookTarget> {
        val target = currentTarget
        return if (target == null || !isEnabled) emptyList() else listOf(target)
    }

    override fun start() {
        workerHandler.post {
            val manager = sessions ?: return@post
            if (listening) return@post
            try {
                manager.addOnActiveSessionsChangedListener(listener, null, workerHandler)
                listening = true
                replaceSessions(manager.getActiveSessions(null))
            } catch (e: SecurityException) {
                stopListening()
                Log.w(TAG, "Cannot read active media sessions", e)
            }
        }
    }

    private fun stopListening() {
        if (listening) sessions?.removeOnActiveSessionsChangedListener(listener)
        listening = false
        replaceSessions(emptyList())
        pauseTime = 0L
        currentTarget = null
    }

    override fun shutdown() {
        workerHandler.post { stopListening() }
    }

    private fun updateFromState(state: Bundle) {
        if (!isEnabled) {
            currentTarget = null
            notifyUpdate()
            return
        }

        val track = state.getString("track", "")
        val artist = state.getString("artist", "")
        val album = state.getString("album", "")
        val isPlaying = state.getBoolean("isPlaying", false)
        val packageName = state.getString("packageName", "")

        if (TextUtils.isEmpty(track)) {
            currentTarget = null
            pauseTime = 0
            notifyUpdate()
            return
        }

        if (!isPlaying) {
            if (pauseTime == 0L) pauseTime = System.currentTimeMillis()
        } else {
            pauseTime = 0
        }

        val extras = Bundle().apply {
            putString(QuickLookTarget.EXTRA_MEDIA_ARTIST, artist)
            putString(QuickLookTarget.EXTRA_MEDIA_ALBUM, album)
            putBoolean(QuickLookTarget.EXTRA_MEDIA_IS_PLAYING, isPlaying)
            putString(QuickLookTarget.EXTRA_MEDIA_PACKAGE, packageName)
        }

        val expiryTime = if (!isPlaying && pauseTime > 0) {
            pauseTime + PAUSE_EXPIRY_MILLIS
        } else 0L

        val subtitle = when {
            !TextUtils.isEmpty(artist) -> artist
            !TextUtils.isEmpty(album) -> album
            else -> null
        }

        currentTarget = QuickLookTarget.Builder("axql_media", QuickLookTarget.TYPE_MEDIA)
            .setTitle(track)
            .setSubtitle(subtitle)
            .setIconResId(R.drawable.ic_music_note)
            .setScore(if (isPlaying) 0.75f else 0.3f)
            .setExpiryTime(expiryTime)
            .setExtras(extras)
            .build()

        notifyUpdate()
    }

    companion object {
        private const val TAG = "MediaProvider"
        private val PAUSE_EXPIRY_MILLIS = TimeUnit.SECONDS.toMillis(30)
    }
}
