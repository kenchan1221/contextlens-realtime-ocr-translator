package com.contextlens.translator

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.contextlens.translator.service.ContextLensAccessibilityService
import com.contextlens.translator.service.TranslatorOverlayService

/**
 * Lightweight transparent activity launched directly from the floating orb when the user taps
 * Record or Burst Mode while running in zero-prompt Accessibility mode. Prompts once for
 * MediaProjection right on top of the current app, upgrades the running service, and finishes.
 */
class ProjectionGrantActivity : Activity() {

    private var requestedAction: String = ACTION_RECORD
    private var includeOverlays: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ContextLensAccessibilityService.setProjectionGrantInProgress(true)
        requestedAction = intent.getStringExtra(EXTRA_AFTER_ACTION) ?: ACTION_RECORD
        includeOverlays = intent.getBooleanExtra(EXTRA_INCLUDE_OVERLAYS, false)

        if (savedInstanceState == null) {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            @Suppress("DEPRECATION")
            startActivityForResult(mgr.createScreenCaptureIntent(), REQ_PROJECTION)
        }
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) {
            ContextLensAccessibilityService.setProjectionGrantInProgress(false)
        }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                val svc = Intent(this, TranslatorOverlayService::class.java).apply {
                    action = TranslatorOverlayService.ACTION_UPGRADE_PROJECTION
                    putExtra(TranslatorOverlayService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(TranslatorOverlayService.EXTRA_RESULT_DATA, data)
                    putExtra(EXTRA_AFTER_ACTION, requestedAction)
                    putExtra(EXTRA_INCLUDE_OVERLAYS, includeOverlays)
                }
                ContextCompat.startForegroundService(this, svc)
            } else {
                Toast.makeText(this, "已取消螢幕錄製授權", Toast.LENGTH_SHORT).show()
            }
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        private const val REQ_PROJECTION = 9104
        const val EXTRA_AFTER_ACTION = "after_action"
        const val EXTRA_INCLUDE_OVERLAYS = "include_overlays"
        const val ACTION_RECORD = "record"
        const val ACTION_BURST = "burst"
    }
}
