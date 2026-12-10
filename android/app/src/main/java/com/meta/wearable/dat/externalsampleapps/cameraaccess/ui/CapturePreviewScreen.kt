/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This source code is licensed under the license found in the
 * LICENSE file in the root directory of this source tree.
 */

package com.meta.wearable.dat.externalsampleapps.cameraaccess.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.meta.wearable.dat.externalsampleapps.cameraaccess.camera.CapturePreview
import safety.media.RawMediaBoundary

/** A stale capture reference can only be dismissed. No media renderer or share route exists. */
@Composable
@Suppress("UNUSED_PARAMETER")
fun CapturePreviewScreen(preview: CapturePreview, onDismiss: () -> Unit,
                         modifier: Modifier = Modifier) {
  Dialog(onDismissRequest = onDismiss) {
    Surface(modifier = modifier, color = Color(0xFFF4F7FA),
            contentColor = Color(0xFF172634), shape = RoundedCornerShape(16.dp)) {
      Column(Modifier.padding(24.dp)) {
        Text(RawMediaBoundary.MESSAGE, modifier = Modifier.testTag("media_boundary_notice"))
        Button(onClick = onDismiss, modifier = Modifier.testTag("close_preview_button")) {
          Text("닫기 · 기존 파일 보존")
        }
      }
    }
  }
}

/** Direct invocation is also blocked; no temporary image write or external export. */
@Suppress("UNUSED_PARAMETER")
internal fun shareCapture(context: Context, preview: CapturePreview): Boolean = false
