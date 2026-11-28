package com.example.core.ergonomics

import com.example.core.model.TimelineState
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Pure ergonomic math helpers for magnetic snapping, stylus fine-scrubbing sensitivity,
 * focal-anchored pinch-to-zoom, and fit-to-timeline zoom calculation.
 */
object TimelineErgonomicsHelper {

  /**
   * Snaps [rawPositionMs] to the closest marker or clip boundary within [thresholdMs]
   * when [snapEnabled] is true.
   */
  fun applySnapIfEnabled(
    rawPositionMs: Long,
    state: TimelineState,
    thresholdMs: Long,
    snapEnabled: Boolean,
    includePlayhead: Boolean = false,
    excludeClipId: String? = null,
  ): Long =
    com.example.core.timeline.TimelineEngine.resolveSnapPosition(
      state = state,
      rawPositionMs = rawPositionMs,
      thresholdMs = thresholdMs,
      snapEnabled = snapEnabled,
      includePlayhead = includePlayhead,
      excludeClipId = excludeClipId,
    ).snappedMs

  /**
   * Magnetic snap for dragging a clip of [clipDurationMs] excluding [movingClipId]'s own edges.
   * Snaps either the clip start or clip end to playhead, markers, `0L`, or neighboring clip edges.
   */
  fun applySnapForClipMove(
    rawStartMs: Long,
    clipDurationMs: Long,
    movingClipId: String,
    state: TimelineState,
    thresholdMs: Long,
    snapEnabled: Boolean,
  ): Long =
    com.example.core.timeline.TimelineEngine.resolveSnapForClipMove(
      state = state,
      rawStartMs = rawStartMs,
      clipDurationMs = clipDurationMs,
      movingClipId = movingClipId,
      thresholdMs = thresholdMs,
      snapEnabled = snapEnabled,
    ).snappedMs

  /**
   * Converts horizontal pointer drag distance in pixels into timeline milliseconds,
   * scaling down automatically when using a Stylus for frame-accurate positioning.
   */
  fun pointerDeltaPxToTimelineMs(
    deltaPx: Float,
    pxPerSecond: Float,
    inputMode: InputDeviceMode,
    directDrag: Boolean = false,
  ): Long {
    if (pxPerSecond <= 0f) return 0L
    val rawMs = (deltaPx / pxPerSecond) * 1000f
    val sensitivity =
      if (directDrag && inputMode == InputDeviceMode.KEYBOARD_MOUSE) {
        1.0f
      } else {
        inputMode.scrubSensitivity
      }
    return (rawMs * sensitivity).roundToLong()
  }

  fun clampZoom(currentScale: Float, factor: Float): Float {
    val safeCurrent = if (currentScale.isFinite() && currentScale > 0f) currentScale else 1.0f
    val safeFactor = if (factor.isFinite() && factor > 0f) factor else 1.0f
    return (safeCurrent * safeFactor).coerceIn(
      TimelineViewportErgonomics.MIN_ZOOM,
      TimelineViewportErgonomics.MAX_ZOOM,
    )
  }

  fun clampTrackHeightScale(currentScale: Float, factor: Float): Float {
    val safeCurrent = if (currentScale.isFinite() && currentScale > 0f) currentScale else 1.0f
    val safeFactor = if (factor.isFinite() && factor > 0f) factor else 1.0f
    return (safeCurrent * safeFactor).coerceIn(
      TimelineViewportErgonomics.MIN_TRACK_HEIGHT_SCALE,
      TimelineViewportErgonomics.MAX_TRACK_HEIGHT_SCALE,
    )
  }

  /**
   * Computes the horizontal scroll offset (px) that keeps the timeline moment under
   * [focalViewportX] anchored during a pinch-to-zoom transition from [oldZoom] to [newZoom].
   */
  fun calculateFocalAnchoredScrollPx(
    currentScrollPx: Float,
    focalViewportX: Float,
    oldZoom: Float,
    newZoom: Float,
  ): Int {
    if (!oldZoom.isFinite() || !newZoom.isFinite() || oldZoom <= 0f || newZoom <= 0f) {
      return currentScrollPx.coerceAtLeast(0f).roundToInt()
    }
    val ratio = newZoom / oldZoom
    val safeFocalX = focalViewportX.coerceAtLeast(0f)
    val safeScroll = currentScrollPx.coerceAtLeast(0f)
    return ((safeScroll + safeFocalX) * ratio - safeFocalX)
      .roundToInt()
      .coerceAtLeast(0)
  }

  /**
   * Computes a zoom scale so the active timeline duration ([totalDurationMs]) fits cleanly
   * inside [viewportWidthDp] without horizontal overflow, clamped to valid zoom bounds.
   */
  fun calculateFitZoomScale(
    viewportWidthDp: Float,
    totalDurationMs: Long,
    baseDpPerSecond: Float = 56f,
    paddingFraction: Float = 0.94f,
  ): Float {
    if (viewportWidthDp <= 0f || totalDurationMs <= 0L || baseDpPerSecond <= 0f) return 1.0f
    val durationSec = (totalDurationMs / 1000f).coerceAtLeast(1f)
    val targetDpPerSecond = (viewportWidthDp * paddingFraction.coerceIn(0.5f, 1f)) / durationSec
    return (targetDpPerSecond / baseDpPerSecond).coerceIn(
      TimelineViewportErgonomics.MIN_ZOOM,
      TimelineViewportErgonomics.MAX_ZOOM,
    )
  }

  data class ViewerPanSnapResult(
    val panNormalizedX: Float,
    val panNormalizedY: Float,
    val snappedToCenterX: Boolean,
    val snappedToCenterY: Boolean,
  )

  fun clampViewerZoom(currentScale: Float, factor: Float): Float {
    val safeCurrent =
      if (currentScale.isFinite() && currentScale > 0f) currentScale else ViewerViewportState.MIN_ZOOM
    val safeFactor = if (factor.isFinite() && factor > 0f) factor else 1.0f
    return (safeCurrent * safeFactor).coerceIn(
      ViewerViewportState.MIN_ZOOM,
      ViewerViewportState.MAX_ZOOM,
    )
  }

  fun applyViewerCenterSnap(
    rawPanNormalizedX: Float,
    rawPanNormalizedY: Float,
    zoomScale: Float,
    magneticCenterSnap: Boolean,
    snapThreshold: Float = ViewerViewportState.CENTER_SNAP_THRESHOLD,
  ): ViewerPanSnapResult {
    val safeZoom =
      if (zoomScale.isFinite()) {
        zoomScale.coerceIn(ViewerViewportState.MIN_ZOOM, ViewerViewportState.MAX_ZOOM)
      } else {
        ViewerViewportState.MIN_ZOOM
      }
    val maxPan = ((safeZoom - 1f) * 0.5f + 0.25f).coerceIn(0.25f, 1.75f)
    val clampedX =
      if (rawPanNormalizedX.isFinite()) rawPanNormalizedX.coerceIn(-maxPan, maxPan) else 0f
    val clampedY =
      if (rawPanNormalizedY.isFinite()) rawPanNormalizedY.coerceIn(-maxPan, maxPan) else 0f

    val safeThreshold = snapThreshold.coerceAtLeast(0f)
    val snapX = magneticCenterSnap && abs(clampedX) <= safeThreshold
    val snapY = magneticCenterSnap && abs(clampedY) <= safeThreshold
    return ViewerPanSnapResult(
      panNormalizedX = if (snapX) 0f else clampedX,
      panNormalizedY = if (snapY) 0f else clampedY,
      snappedToCenterX = snapX,
      snappedToCenterY = snapY,
    )
  }
}
