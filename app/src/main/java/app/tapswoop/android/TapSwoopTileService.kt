package app.tapswoop.android

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * 1-tap Quick Settings tile for starting or stopping a TapSwoop recording.
 *
 * When idle, tapping collapses the shade and launches [MainActivity] with
 * [MainActivity.ACTION_QUICK_RECORD] so Android's required MediaProjection
 * prompt opens directly using the user's saved mic/device-audio/camera
 * preferences. When recording or paused, tapping stops the active take.
 */
class TapSwoopTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        val action = Runnable {
            when (CaptureSession.phase) {
                CaptureSession.Phase.RECORDING, CaptureSession.Phase.PAUSED -> {
                    CaptureSession.onStopFromTray()
                }
                CaptureSession.Phase.FINALIZING -> Unit
                CaptureSession.Phase.IDLE -> launchQuickRecord()
            }
            syncTile()
        }
        if (isLocked) unlockAndRun(action) else action.run()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun launchQuickRecord() {
        val intent = Intent(this, MainActivity::class.java).apply {
            action = MainActivity.ACTION_QUICK_RECORD
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pending = PendingIntent.getActivity(
                this,
                QUICK_RECORD_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            startActivityAndCollapse(pending)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        when (CaptureSession.phase) {
            CaptureSession.Phase.IDLE -> {
                tile.state = Tile.STATE_INACTIVE
                tile.label = getString(R.string.quick_tile_label)
                tile.subtitle = getString(R.string.quick_tile_subtitle_idle)
                tile.contentDescription = getString(R.string.quick_tile_desc_idle)
            }
            CaptureSession.Phase.RECORDING -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = getString(R.string.quick_tile_label)
                tile.subtitle = getString(R.string.quick_tile_subtitle_recording)
                tile.contentDescription = getString(R.string.quick_tile_desc_recording)
            }
            CaptureSession.Phase.PAUSED -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = getString(R.string.quick_tile_label)
                tile.subtitle = getString(R.string.quick_tile_subtitle_paused)
                tile.contentDescription = getString(R.string.quick_tile_desc_paused)
            }
            CaptureSession.Phase.FINALIZING -> {
                tile.state = Tile.STATE_UNAVAILABLE
                tile.label = getString(R.string.quick_tile_label)
                tile.subtitle = getString(R.string.quick_tile_subtitle_saving)
                tile.contentDescription = getString(R.string.quick_tile_subtitle_saving)
            }
        }
        tile.updateTile()
    }

    companion object {
        private const val QUICK_RECORD_REQUEST_CODE = 0x5107

        fun requestRefresh(context: Context?) {
            val app = context?.applicationContext ?: return
            runCatching {
                requestListeningState(app, ComponentName(app, TapSwoopTileService::class.java))
            }
        }
    }
}
