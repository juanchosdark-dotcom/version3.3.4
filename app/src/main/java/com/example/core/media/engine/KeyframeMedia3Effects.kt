package com.example.core.media.engine

import android.content.Context
import android.graphics.Matrix
import android.opengl.GLES20
import android.opengl.Matrix as GlMatrix
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.Brightness
import androidx.media3.effect.Contrast
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.HslAdjustment
import androidx.media3.effect.MatrixTransformation
import androidx.media3.effect.RgbAdjustment
import androidx.media3.effect.RgbMatrix
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.effect.SingleColorLut
import android.util.LruCache
import com.example.core.model.AdjustmentClipConfig
import com.example.core.model.BuiltInLutPresets
import com.example.core.model.ClipTransition
import com.example.core.model.ColorGradeBounds
import com.example.core.model.ColorGradeStageParams
import com.example.core.model.ColorGradingEngine
import com.example.core.model.DepthBlurMaskMode
import com.example.core.model.EvaluatedClipProperties
import com.example.core.model.LutPreset
import com.example.core.model.SpeedCurveEngine
import com.example.core.model.SpeedCurvePoint
import com.example.core.model.TimelineClip
import com.example.core.model.TransitionType
import com.example.core.model.VideoClipConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Time-varying Media3 [RgbMatrix] shader effect applying keyframed clip opacity
 * deterministically at each frame's `presentationTimeUs` across preview and export.
 */
@OptIn(UnstableApi::class)
class AnimatedOpacityRgbEffect(
  private val opacityProvider: (presentationTimeUs: Long) -> Float,
) : RgbMatrix {

  override fun getMatrix(presentationTimeUs: Long, useHdr: Boolean): FloatArray {
    val alpha = opacityProvider(presentationTimeUs).coerceIn(0.05f, 1.0f)
    return FloatArray(16).apply {
      GlMatrix.setIdentityM(this, 0)
      GlMatrix.scaleM(this, 0, alpha, alpha, alpha)
    }
  }

  override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false
}

/**
 * Resolved frame parameters for [SelectiveDepthBlurEffect] supporting rack-focus keyframes and
 * consistent optical bokeh across 540p proxy preview and 1080p export.
 */
data class SelectiveDepthBlurParams(
  val strength: Float = 0.0f,
  val radiusPx540p: Float = ColorGradeBounds.DEFAULT_DEPTH_BLUR_RADIUS,
  val feather: Float = ColorGradeBounds.DEFAULT_DEPTH_BLUR_FEATHER,
  val mode: DepthBlurMaskMode = DepthBlurMaskMode.RADIAL,
  val focusX: Float = ColorGradeBounds.DEFAULT_DEPTH_FOCUS_COORD,
  val focusY: Float = ColorGradeBounds.DEFAULT_DEPTH_FOCUS_COORD,
  val focusRange: Float = ColorGradeBounds.DEFAULT_DEPTH_FOCUS_RANGE,
)

/**
 * OpenGL ES Media3 [GlEffect] implementing optical lens blur with radial, linear (tilt-shift),
 * and foreground-subject coherence masking plus per-frame rack-focus keyframe interpolation.
 */
@OptIn(UnstableApi::class)
class SelectiveDepthBlurEffect(
  private val paramsProvider: (presentationTimeUs: Long) -> SelectiveDepthBlurParams,
) : GlEffect {

  override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
    SelectiveDepthBlurShaderProgram(useHdr = useHdr, paramsProvider = paramsProvider)

  override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false
}

@OptIn(UnstableApi::class)
private class SelectiveDepthBlurShaderProgram(
  useHdr: Boolean,
  private val paramsProvider: (presentationTimeUs: Long) -> SelectiveDepthBlurParams,
) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity = */ 1) {

  private var width: Int = 540
  private var height: Int = 540

  private val glProgram: GlProgram =
    try {
      GlProgram(VERTEX_SHADER_GLSL, FRAGMENT_SHADER_GLSL).apply {
        setBufferAttribute(
          "aFramePosition",
          GlUtil.getNormalizedCoordinateBounds(),
          GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
        )
      }
    } catch (e: GlUtil.GlException) {
      throw VideoFrameProcessingException(e)
    }

  override fun configure(inputWidth: Int, inputHeight: Int): Size {
    width = inputWidth.coerceAtLeast(1)
    height = inputHeight.coerceAtLeast(1)
    return Size(width, height)
  }

  override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
    val p = paramsProvider(presentationTimeUs)
    val scaledRadiusPx =
      KeyframeMedia3Effects.resolveDepthBlurRadiusForHeight(
        baseRadiusPx540p = p.radiusPx540p,
        blurStrength = p.strength,
        frameHeight = height,
      )
    val modeIndex =
      when (p.mode) {
        DepthBlurMaskMode.RADIAL -> 0
        DepthBlurMaskMode.LINEAR -> 1
        DepthBlurMaskMode.FOREGROUND_SUBJECT -> 2
      }
    try {
      glProgram.use()
      glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
      glProgram.setFloatsUniform("uTexelSize", floatArrayOf(1f / width.toFloat(), 1f / height.toFloat()))
      glProgram.setFloatUniform("uBlurStrength", p.strength.coerceIn(0f, 1f))
      glProgram.setFloatUniform("uBlurRadiusPx", scaledRadiusPx)
      glProgram.setFloatUniform("uFeather", ColorGradeBounds.clampDepthBlurFeather(p.feather))
      glProgram.setFloatsUniform(
        "uFocusPoint",
        floatArrayOf(
          ColorGradeBounds.clampDepthFocusCoord(p.focusX),
          ColorGradeBounds.clampDepthFocusCoord(p.focusY),
        ),
      )
      glProgram.setFloatUniform("uFocusRange", ColorGradeBounds.clampDepthFocusRange(p.focusRange))
      glProgram.setIntUniform("uMaskMode", modeIndex)
      glProgram.bindAttributesAndUniforms()
      GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
      GlUtil.checkGlError()
    } catch (e: GlUtil.GlException) {
      throw VideoFrameProcessingException(e, presentationTimeUs)
    }
  }

  override fun release() {
    super.release()
    try {
      glProgram.delete()
    } catch (e: GlUtil.GlException) {
      throw VideoFrameProcessingException(e)
    }
  }

  companion object {
    private const val VERTEX_SHADER_GLSL = """
      #version 100
      attribute vec4 aFramePosition;
      varying vec2 vTexSamplingCoord;
      void main() {
        gl_Position = aFramePosition;
        vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
      }
    """

    private const val FRAGMENT_SHADER_GLSL = """
      #version 100
      precision mediump float;
      uniform sampler2D uTexSampler;
      uniform vec2 uTexelSize;
      uniform float uBlurStrength;
      uniform float uBlurRadiusPx;
      uniform float uFeather;
      uniform vec2 uFocusPoint;
      uniform float uFocusRange;
      uniform int uMaskMode;
      varying vec2 vTexSamplingCoord;

      float computeMaskWeight(vec2 uv, vec4 centerColor, vec4 focusColor) {
        if (uMaskMode == 1) {
          float band = uFocusRange * 0.8;
          float d = abs(uv.y - uFocusPoint.y);
          return smoothstep(band, band + uFeather * 0.5, d);
        }
        float d = distance(uv, uFocusPoint);
        if (uMaskMode == 2) {
          float spatial = smoothstep(uFocusRange * 0.85, uFocusRange * 0.85 + uFeather * 0.55, d);
          float colorDiff = length(centerColor.rgb - focusColor.rgb);
          float similarity = clamp(1.0 - colorDiff * 1.45, 0.0, 1.0);
          return clamp(spatial * (1.0 - similarity * 0.72), 0.0, 1.0);
        }
        return smoothstep(uFocusRange, uFocusRange + uFeather * 0.55, d);
      }

      void main() {
        vec4 center = texture2D(uTexSampler, vTexSamplingCoord);
        if (uBlurStrength <= 0.005 || uBlurRadiusPx <= 0.1) {
          gl_FragColor = center;
          return;
        }
        vec4 focusSample = texture2D(uTexSampler, uFocusPoint);
        float maskWeight = computeMaskWeight(vTexSamplingCoord, center, focusSample);
        float effRadius = uBlurRadiusPx * maskWeight;
        if (effRadius <= 0.15) {
          gl_FragColor = center;
          return;
        }

        vec2 stepSize = uTexelSize * effRadius;
        vec4 accum = center * 1.5;
        float totalW = 1.5;

        accum += texture2D(uTexSampler, clamp(vTexSamplingCoord + vec2( 0.866,  0.500) * stepSize, 0.001, 0.999));
        accum += texture2D(uTexSampler, clamp(vTexSamplingCoord + vec2(-0.866,  0.500) * stepSize, 0.001, 0.999));
        accum += texture2D(uTexSampler, clamp(vTexSamplingCoord + vec2( 0.866, -0.500) * stepSize, 0.001, 0.999));
        accum += texture2D(uTexSampler, clamp(vTexSamplingCoord + vec2(-0.866, -0.500) * stepSize, 0.001, 0.999));
        accum += texture2D(uTexSampler, clamp(vTexSamplingCoord + vec2( 0.000,  1.000) * stepSize, 0.001, 0.999));
        accum += texture2D(uTexSampler, clamp(vTexSamplingCoord + vec2( 0.000, -1.000) * stepSize, 0.001, 0.999));
        totalW += 6.0;

        vec2 innerStep = stepSize * 0.52;
        accum += texture2D(uTexSampler, clamp(vTexSamplingCoord + vec2( 0.707,  0.707) * innerStep, 0.001, 0.999)) * 0.85;
        accum += texture2D(uTexSampler, clamp(vTexSamplingCoord + vec2(-0.707,  0.707) * innerStep, 0.001, 0.999)) * 0.85;
        accum += texture2D(uTexSampler, clamp(vTexSamplingCoord + vec2( 0.707, -0.707) * innerStep, 0.001, 0.999)) * 0.85;
        accum += texture2D(uTexSampler, clamp(vTexSamplingCoord + vec2(-0.707, -0.707) * innerStep, 0.001, 0.999)) * 0.85;
        totalW += 3.4;

        gl_FragColor = accum / totalW;
      }
    """
  }
}

data class ChromaticGlitchParams(
  val chromaticAberration: Float = 0.0f,
  val glitchIntensity: Float = 0.0f,
  val vignette: Float = 0.0f,
)

/**
 * OpenGL ES Media3 [GlEffect] implementing radial/horizontal RGB chromatic aberration,
 * scanline glitch displacement, and edge vignette.
 */
@OptIn(UnstableApi::class)
class ChromaticGlitchGlEffect(
  private val paramsProvider: (presentationTimeUs: Long) -> ChromaticGlitchParams,
) : GlEffect {

  override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
    ChromaticGlitchShaderProgram(useHdr = useHdr, paramsProvider = paramsProvider)

  override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false
}

@OptIn(UnstableApi::class)
private class ChromaticGlitchShaderProgram(
  useHdr: Boolean,
  private val paramsProvider: (presentationTimeUs: Long) -> ChromaticGlitchParams,
) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity = */ 1) {

  private var width: Int = 540
  private var height: Int = 540

  private val glProgram: GlProgram =
    try {
      GlProgram(VERTEX_SHADER_GLSL, FRAGMENT_SHADER_GLSL).apply {
        setBufferAttribute(
          "aFramePosition",
          GlUtil.getNormalizedCoordinateBounds(),
          GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
        )
      }
    } catch (e: GlUtil.GlException) {
      throw VideoFrameProcessingException(e)
    }

  override fun configure(inputWidth: Int, inputHeight: Int): Size {
    width = inputWidth.coerceAtLeast(1)
    height = inputHeight.coerceAtLeast(1)
    return Size(width, height)
  }

  override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
    val p = paramsProvider(presentationTimeUs)
    val timeSec = (presentationTimeUs.coerceAtLeast(0L) / 1_000_000.0f)
    try {
      glProgram.use()
      glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
      glProgram.setFloatUniform("uChromatic", p.chromaticAberration.coerceIn(0f, 1f))
      glProgram.setFloatUniform("uGlitch", p.glitchIntensity.coerceIn(0f, 1f))
      glProgram.setFloatUniform("uVignette", p.vignette.coerceIn(0f, 1f))
      glProgram.setFloatUniform("uTimeSec", timeSec)
      glProgram.bindAttributesAndUniforms()
      GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
      GlUtil.checkGlError()
    } catch (e: GlUtil.GlException) {
      throw VideoFrameProcessingException(e, presentationTimeUs)
    }
  }

  override fun release() {
    super.release()
    try {
      glProgram.delete()
    } catch (e: GlUtil.GlException) {
      throw VideoFrameProcessingException(e)
    }
  }

  companion object {
    private const val VERTEX_SHADER_GLSL = """
      #version 100
      attribute vec4 aFramePosition;
      varying vec2 vTexSamplingCoord;
      void main() {
        gl_Position = aFramePosition;
        vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
      }
    """

    private const val FRAGMENT_SHADER_GLSL = """
      #version 100
      precision mediump float;
      uniform sampler2D uTexSampler;
      uniform float uChromatic;
      uniform float uGlitch;
      uniform float uVignette;
      uniform float uTimeSec;
      varying vec2 vTexSamplingCoord;

      float hash12(vec2 p) {
        return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453123);
      }

      void main() {
        vec2 uv = vTexSamplingCoord;
        if (uGlitch > 0.005) {
          float slice = floor(uv.y * 26.0);
          float pulse = hash12(vec2(slice, floor(uTimeSec * 14.0)));
          if (pulse > 1.0 - (0.35 * uGlitch)) {
            float jitter = (hash12(vec2(slice + 5.0, floor(uTimeSec * 18.0))) - 0.5) * 0.075 * uGlitch;
            uv.x = fract(uv.x + jitter);
          }
        }

        float totalShift = uChromatic * 0.014 + uGlitch * 0.010;
        vec2 centerDir = (uv - vec2(0.5, 0.5)) * 1.3;
        vec2 caOffset = vec2(totalShift, 0.0) + centerDir * (uChromatic * 0.008);

        float r = texture2D(uTexSampler, clamp(uv + caOffset, 0.001, 0.999)).r;
        float g = texture2D(uTexSampler, clamp(uv, 0.001, 0.999)).g;
        float b = texture2D(uTexSampler, clamp(uv - caOffset, 0.001, 0.999)).b;
        float a = texture2D(uTexSampler, clamp(uv, 0.001, 0.999)).a;

        vec3 rgb = vec3(r, g, b);
        if (uGlitch > 0.005) {
          float scan = 1.0 - (0.14 * uGlitch * abs(sin(uv.y * 220.0 + uTimeSec * 20.0)));
          rgb *= scan;
        }
        if (uVignette > 0.005) {
          float dist = distance(uv, vec2(0.5, 0.5));
          float vig = smoothstep(0.88 - (0.28 * uVignette), 0.25, dist);
          rgb *= mix(1.0, vig, uVignette * 0.85);
        }
        gl_FragColor = vec4(rgb, a);
      }
    """
  }
}

/**
 * Deterministic transition visual state shared across Compose preview standby and Media3 GL shaders.
 */
data class ClipTransitionVisualState(
  val type: TransitionType? = null,
  val alpha: Float = 1.0f,
  val flashColorWhiteFraction: Float = 0.0f,
  val slideOffsetXFraction: Float = 0.0f,
  val wipeVisibleFraction: Float = 1.0f,
  val wipeFromRight: Boolean = false,
) {
  val isActive: Boolean
    get() = type != null
}

object TransitionVisualMath {
  private fun smoothstep(t: Float): Float {
    val x = t.coerceIn(0f, 1f)
    return x * x * (3f - 2f * x)
  }

  fun evaluate(
    transitionIn: ClipTransition?,
    transitionOut: ClipTransition?,
    offsetMs: Long,
    clipDurationMs: Long,
  ): ClipTransitionVisualState {
    val safeDuration = clipDurationMs.coerceAtLeast(1L)
    val safeOffset = offsetMs.coerceIn(0L, safeDuration)

    if (transitionIn != null && transitionIn.durationMs > 0L && safeOffset < transitionIn.durationMs) {
      val dur = minOf(transitionIn.durationMs, safeDuration).coerceAtLeast(1L).toFloat()
      val t = smoothstep(safeOffset.toFloat() / dur)
      return when (transitionIn.type) {
        TransitionType.CROSS_DISSOLVE ->
          ClipTransitionVisualState(type = transitionIn.type, alpha = 0.25f + 0.75f * t)
        TransitionType.FADE_BLACK ->
          ClipTransitionVisualState(type = transitionIn.type, alpha = t, flashColorWhiteFraction = 0.0f)
        TransitionType.FADE_WHITE ->
          ClipTransitionVisualState(type = transitionIn.type, alpha = t, flashColorWhiteFraction = 1.0f)
        TransitionType.SLIDE_LEFT ->
          ClipTransitionVisualState(type = transitionIn.type, slideOffsetXFraction = 1.0f - t)
        TransitionType.SLIDE_RIGHT ->
          ClipTransitionVisualState(type = transitionIn.type, slideOffsetXFraction = -(1.0f - t))
        TransitionType.WIPE_LEFT ->
          ClipTransitionVisualState(type = transitionIn.type, wipeVisibleFraction = t, wipeFromRight = false)
        TransitionType.WIPE_RIGHT ->
          ClipTransitionVisualState(type = transitionIn.type, wipeVisibleFraction = t, wipeFromRight = true)
      }
    }

    if (transitionOut != null && transitionOut.durationMs > 0L) {
      val durLong = minOf(transitionOut.durationMs, safeDuration).coerceAtLeast(1L)
      val outStart = safeDuration - durLong
      if (safeOffset >= outStart) {
        val elapsedOut = (safeOffset - outStart).toFloat() / durLong.toFloat()
        val t = smoothstep(elapsedOut)
        return when (transitionOut.type) {
          TransitionType.CROSS_DISSOLVE ->
            ClipTransitionVisualState(type = transitionOut.type, alpha = 1.0f - 0.75f * t)
          TransitionType.FADE_BLACK ->
            ClipTransitionVisualState(type = transitionOut.type, alpha = 1.0f - t, flashColorWhiteFraction = 0.0f)
          TransitionType.FADE_WHITE ->
            ClipTransitionVisualState(type = transitionOut.type, alpha = 1.0f - t, flashColorWhiteFraction = 1.0f)
          TransitionType.SLIDE_LEFT ->
            ClipTransitionVisualState(type = transitionOut.type, slideOffsetXFraction = -t)
          TransitionType.SLIDE_RIGHT ->
            ClipTransitionVisualState(type = transitionOut.type, slideOffsetXFraction = t)
          TransitionType.WIPE_LEFT ->
            ClipTransitionVisualState(type = transitionOut.type, wipeVisibleFraction = 1.0f - t, wipeFromRight = true)
          TransitionType.WIPE_RIGHT ->
            ClipTransitionVisualState(type = transitionOut.type, wipeVisibleFraction = 1.0f - t, wipeFromRight = false)
        }
      }
    }

    return ClipTransitionVisualState()
  }
}

@OptIn(UnstableApi::class)
class ClipTransitionGlEffect(
  private val stateProvider: (presentationTimeUs: Long) -> ClipTransitionVisualState,
) : GlEffect {
  override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
    ClipTransitionShaderProgram(useHdr = useHdr, stateProvider = stateProvider)

  override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false
}

@OptIn(UnstableApi::class)
private class ClipTransitionShaderProgram(
  useHdr: Boolean,
  private val stateProvider: (presentationTimeUs: Long) -> ClipTransitionVisualState,
) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity = */ 1) {

  private var width: Int = 540
  private var height: Int = 540

  private val glProgram: GlProgram =
    try {
      GlProgram(VERTEX_SHADER_GLSL, FRAGMENT_SHADER_GLSL).apply {
        setBufferAttribute(
          "aFramePosition",
          GlUtil.getNormalizedCoordinateBounds(),
          GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
        )
      }
    } catch (e: GlUtil.GlException) {
      throw VideoFrameProcessingException(e)
    }

  override fun configure(inputWidth: Int, inputHeight: Int): Size {
    width = inputWidth.coerceAtLeast(1)
    height = inputHeight.coerceAtLeast(1)
    return Size(width, height)
  }

  override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
    val st = stateProvider(presentationTimeUs)
    try {
      glProgram.use()
      glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
      glProgram.setFloatUniform("uAlpha", st.alpha.coerceIn(0f, 1f))
      glProgram.setFloatUniform("uFlashWhite", st.flashColorWhiteFraction.coerceIn(0f, 1f))
      glProgram.setFloatUniform("uSlideX", st.slideOffsetXFraction.coerceIn(-1f, 1f))
      glProgram.setFloatUniform("uWipeVisible", st.wipeVisibleFraction.coerceIn(0f, 1f))
      glProgram.setIntUniform("uWipeFromRight", if (st.wipeFromRight) 1 else 0)
      glProgram.bindAttributesAndUniforms()
      GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
      GlUtil.checkGlError()
    } catch (e: GlUtil.GlException) {
      throw VideoFrameProcessingException(e, presentationTimeUs)
    }
  }

  override fun release() {
    super.release()
    try {
      glProgram.delete()
    } catch (e: GlUtil.GlException) {
      throw VideoFrameProcessingException(e)
    }
  }

  companion object {
    private const val VERTEX_SHADER_GLSL = """
      #version 100
      attribute vec4 aFramePosition;
      varying vec2 vTexSamplingCoord;
      void main() {
        gl_Position = aFramePosition;
        vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
      }
    """

    private const val FRAGMENT_SHADER_GLSL = """
      #version 100
      precision mediump float;
      uniform sampler2D uTexSampler;
      uniform float uAlpha;
      uniform float uFlashWhite;
      uniform float uSlideX;
      uniform float uWipeVisible;
      uniform int uWipeFromRight;
      varying vec2 vTexSamplingCoord;

      void main() {
        vec2 shiftedUv = vec2(vTexSamplingCoord.x - uSlideX, vTexSamplingCoord.y);
        if (shiftedUv.x < 0.0 || shiftedUv.x > 1.0) {
          gl_FragColor = vec4(vec3(uFlashWhite), 1.0);
          return;
        }
        float wipeMask = 1.0;
        if (uWipeVisible < 0.999) {
          if (uWipeFromRight == 1) {
            wipeMask = smoothstep(1.0 - uWipeVisible - 0.015, 1.0 - uWipeVisible + 0.015, shiftedUv.x);
          } else {
            wipeMask = 1.0 - smoothstep(uWipeVisible - 0.015, uWipeVisible + 0.015, shiftedUv.x);
          }
        }
        vec4 src = texture2D(uTexSampler, clamp(shiftedUv, 0.001, 0.999));
        vec3 bg = vec3(uFlashWhite);
        vec3 mixed = mix(bg, src.rgb, clamp(uAlpha * wipeMask, 0.0, 1.0));
        gl_FragColor = vec4(mixed, src.a);
      }
    """
  }
}

/**
 * Shared deterministic Media3 visual-effect pipeline used by both [CompositionCompiler]
 * (final export / 540p proxy compilation) and [com.example.core.media.playback.PreviewPlayerController]
 * (real-time preview playback) to guarantee preview/render parity.
 *
 * Processing order is strictly:
 * 1. Geometric Transform
 * 2. Selective Optical Depth / Lens Blur (when active or rack-focus keyframed)
 * 3. Base Adjustments (Exposure/Brightness, Contrast, Temp/Tint, Saturation, Vibrance/Whites/Blacks, Lift/Gamma/Gain)
 * 4. LUT Application (3D LUT cube via [SingleColorLut])
 * 5. Opacity / Blend
 */
@OptIn(UnstableApi::class)
object KeyframeMedia3Effects {

  /**
   * Scales an optical bokeh radius calibrated at 540p preview resolution to any render height
   * (e.g. 540p proxy -> `1.0x`, 1080p export -> `2.0x`) for exact preview/export parity.
   */
  fun resolveDepthBlurRadiusForHeight(
    baseRadiusPx540p: Float,
    blurStrength: Float,
    frameHeight: Int,
  ): Float {
    val safeRadius = ColorGradeBounds.clampDepthBlurRadius(baseRadiusPx540p)
    val safeStrength = ColorGradeBounds.clampDepthBlur(blurStrength)
    val heightScale = frameHeight.coerceAtLeast(1).toFloat() / 540.0f
    return (safeRadius * safeStrength * heightScale).coerceIn(0f, 96f)
  }

  /**
   * Maps a frame timestamp `presentationTimeUs` (in clip-source time starting at `0`)
   * onto the clip's timeline-relative keyframe offset in milliseconds, accounting for [speed].
   */
  fun presentationTimeUsToClipOffsetMs(
    presentationTimeUs: Long,
    clipDurationMs: Long,
    speed: Float = 1.0f,
    sourceSpanMs: Long = 0L,
    speedCurve: List<SpeedCurvePoint> = emptyList(),
  ): Long {
    val safeSpeed = speed.coerceIn(0.25f, 4.0f)
    val sourceElapsedMs = presentationTimeUs.coerceAtLeast(0L).toDouble() / 1_000.0
    val clipOffsetMs =
      if (SpeedCurveEngine.hasVariableCurve(speedCurve) && sourceSpanMs > 0L) {
        SpeedCurveEngine.sourceOffsetMsToTimelineMsDouble(
          sourceOffsetMs = sourceElapsedMs,
          sourceSpanMs = sourceSpanMs,
          baseSpeed = safeSpeed,
          speedCurve = speedCurve,
        ).roundToLong()
      } else {
        (sourceElapsedMs / safeSpeed.toDouble()).roundToLong()
      }
    return clipOffsetMs.coerceIn(0L, clipDurationMs.coerceAtLeast(0L))
  }

  /**
   * Evaluates a [TimelineClip] deterministically at [presentationTimeUs] inside the clip.
   */
  fun evaluateClipAtPresentationUs(
    clip: TimelineClip,
    presentationTimeUs: Long,
  ): EvaluatedClipProperties {
    val offsetMs =
      presentationTimeUsToClipOffsetMs(
        presentationTimeUs = presentationTimeUs,
        clipDurationMs = clip.durationMs,
        speed = clip.speed,
        sourceSpanMs = clip.sourceSpanMs,
        speedCurve = clip.speedCurve,
      )
    return clip.evaluatePropertiesAt(offsetMs)
  }

  fun evaluateTransitionAtPresentationUs(
    clip: TimelineClip,
    presentationTimeUs: Long,
  ): ClipTransitionVisualState {
    val cfg = clip.videoConfig ?: return ClipTransitionVisualState()
    if (cfg.transitionIn == null && cfg.transitionOut == null) return ClipTransitionVisualState()
    val offsetMs =
      presentationTimeUsToClipOffsetMs(
        presentationTimeUs = presentationTimeUs,
        clipDurationMs = clip.durationMs,
        speed = clip.speed,
        sourceSpanMs = clip.sourceSpanMs,
        speedCurve = clip.speedCurve,
      )
    return TransitionVisualMath.evaluate(
      transitionIn = cfg.transitionIn,
      transitionOut = cfg.transitionOut,
      offsetMs = offsetMs,
      clipDurationMs = clip.durationMs,
    )
  }

  /**
   * Builds the deterministic Android 2D transform [Matrix] matching preview and final export.
   */
  fun buildTransformMatrix(evaluated: EvaluatedClipProperties): Matrix =
    Matrix().apply {
      if (evaluated.rotationDegrees != 0.0f) {
        postRotate(evaluated.rotationDegrees)
      }
      if (evaluated.scale != 1.0f) {
        postScale(evaluated.scale, evaluated.scale)
      }
      if (evaluated.offsetX != 0.0f || evaluated.offsetY != 0.0f) {
        postTranslate(
          evaluated.offsetX.coerceIn(-1.5f, 1.5f),
          evaluated.offsetY.coerceIn(-1.5f, 1.5f),
        )
      }
    }

  /**
   * Builds per-clip Media3 GL [Effect]s for a single [clip] (used directly per [androidx.media3.transformer.EditedMediaItem]).
   */
  fun buildEffectsForClip(
    clip: TimelineClip,
    adjustment: AdjustmentClipConfig?,
    customLutPresets: List<LutPreset> = BuiltInLutPresets.registeredCustomPresets(),
  ): List<Effect> =
    buildEffectsWithEvaluator(
      videoCfg = clip.videoConfig,
      adjustment = adjustment,
      customLutPresets = customLutPresets,
      transitionEvaluator =
        if (clip.videoConfig?.transitionIn != null || clip.videoConfig?.transitionOut != null) {
          { presentationTimeUs -> evaluateTransitionAtPresentationUs(clip, presentationTimeUs) }
        } else {
          null
        },
      evaluator = { presentationTimeUs ->
        evaluateClipAtPresentationUs(clip, presentationTimeUs)
      },
    )

  /**
   * Builds Media3 GL [Effect]s given a [videoCfg], optional [adjustment], and custom
   * timestamp [evaluator] in strict deterministic order:
   * Transform -> Clip Base Adjustments -> Clip Lift/Gamma/Gain & LUT -> Adjustment Base -> Adjustment Lift/Gamma/Gain & LUT -> Opacity/Blend -> Depth Blur (if active) -> Transition (if active).
   */
  fun buildEffectsWithEvaluator(
    videoCfg: VideoClipConfig?,
    adjustment: AdjustmentClipConfig?,
    hasKeyframesOverride: Boolean? = null,
    hasAnimatedOpacityOverride: Boolean? = null,
    customLutPresets: List<LutPreset> = BuiltInLutPresets.registeredCustomPresets(),
    hasTransitionOverride: Boolean? = null,
    transitionEvaluator: ((presentationTimeUs: Long) -> ClipTransitionVisualState)? = null,
    evaluator: (presentationTimeUs: Long) -> EvaluatedClipProperties,
  ): List<Effect> {
    val effects = mutableListOf<Effect>()
    val pipeline =
      ColorGradingEngine.buildPipeline(
        videoCfg = videoCfg,
        adjustmentCfg = adjustment,
        customPresets = customLutPresets,
      )

    // 0. Geometric transform
    var shouldEmitAnimatedOpacity = false
    videoCfg?.let { cfg ->
      val hasKeyframes = hasKeyframesOverride ?: cfg.keyframes.isNotEmpty()
      val hasTranslation = cfg.offsetX != 0.0f || cfg.offsetY != 0.0f
      val hasScaleOrRotate = cfg.scale != 1.0f || cfg.rotationDegrees != 0.0f

      if (hasKeyframes || hasTranslation) {
        effects.add(
          MatrixTransformation { presentationTimeUs ->
            buildTransformMatrix(evaluator(presentationTimeUs))
          },
        )
      } else if (hasScaleOrRotate) {
        effects.add(
          ScaleAndRotateTransformation.Builder()
            .setScale(cfg.scale.coerceIn(0.1f, 4.0f), cfg.scale.coerceIn(0.1f, 4.0f))
            .setRotationDegrees(cfg.rotationDegrees)
            .build(),
        )
      }

      shouldEmitAnimatedOpacity =
        hasAnimatedOpacityOverride
          ?: (cfg.opacity < 0.99f || cfg.keyframes.any { it.opacity < 0.99f })

      // 1 & 2. Clip Stage 1 (Base Adjustments) -> Clip Stage 2 (Lift/Gamma/Gain & LUT)
      appendScalarBaseEffects(effects, pipeline.clipBaseStage)
      appendToneAndLutCubeEffect(effects, pipeline.clipBaseStage, pipeline.clipLutStage)
    }

    // Adjustment layer (Base Adjustments -> Lift/Gamma/Gain & LUT, scaled by layer blendOpacity)
    pipeline.adjustmentBaseStage?.let { adjBase ->
      appendScalarBaseEffects(effects, adjBase)
      appendToneAndLutCubeEffect(effects, adjBase, pipeline.adjustmentLutStage)
    } ?: pipeline.adjustmentLutStage?.let { adjLut ->
      appendToneAndLutCubeEffect(effects, null, adjLut)
    }

    // 3. Stage 3: Opacity / Blend
    if (shouldEmitAnimatedOpacity) {
      effects.add(
        AnimatedOpacityRgbEffect { presentationTimeUs ->
          evaluator(presentationTimeUs).opacity
        },
      )
    }

    // 4. Selective Optical Depth / Lens Blur (emitted only when enabled or keyframed)
    val adjDepth = pipeline.adjustmentBaseStage?.depthBlur ?: 0f
    val hasDepth =
      pipeline.combinedGrade.depthBlur > 0.005f ||
        (videoCfg?.keyframes?.any { (it.depthBlur ?: 0f) > 0.005f } == true)
    if (hasDepth) {
      val adjStage = pipeline.adjustmentBaseStage
      val useAdjOverlay = adjDepth > 0.005f && adjStage != null
      val staticRadius =
        if (useAdjOverlay) adjStage!!.depthBlurRadius
        else videoCfg?.depthBlurRadius ?: ColorGradeBounds.DEFAULT_DEPTH_BLUR_RADIUS
      val staticFeather =
        if (useAdjOverlay) adjStage!!.depthBlurFeather
        else videoCfg?.depthBlurFeather ?: ColorGradeBounds.DEFAULT_DEPTH_BLUR_FEATHER
      val staticMode =
        if (useAdjOverlay) adjStage!!.depthBlurMode
        else videoCfg?.depthBlurMode ?: DepthBlurMaskMode.RADIAL

      effects.add(
        SelectiveDepthBlurEffect { presentationTimeUs ->
          val evaluated = evaluator(presentationTimeUs)
          val totalStrength = (evaluated.depthBlur + adjDepth).coerceIn(0f, 1f)
          val fx = if (useAdjOverlay) adjStage!!.depthFocusX else evaluated.depthFocusX
          val fy = if (useAdjOverlay) adjStage!!.depthFocusY else evaluated.depthFocusY
          val range = if (useAdjOverlay) adjStage!!.depthFocusRange else evaluated.depthFocusRange
          SelectiveDepthBlurParams(
            strength = totalStrength,
            radiusPx540p = staticRadius,
            feather = staticFeather,
            mode = staticMode,
            focusX = fx,
            focusY = fy,
            focusRange = range,
          )
        },
      )
    }

    // 5. Cut transitions (emitted strictly when transitionIn or transitionOut is configured)
    val hasTransitions =
      hasTransitionOverride ?: (videoCfg?.transitionIn != null || videoCfg?.transitionOut != null)
    if (hasTransitions && transitionEvaluator != null) {
      effects.add(ClipTransitionGlEffect(transitionEvaluator))
    }

    // 6. Chromatic aberration, Glitch, and explicit Vignette shader pass
    val ca = pipeline.combinedGrade.chromaticAberration
    val glitch = pipeline.combinedGrade.glitchIntensity
    val explicitVignette =
      (videoCfg?.vignette ?: 0f) + (adjustment?.let { it.vignette * it.blendOpacity } ?: 0f)
    if (ca > 0.005f || glitch > 0.005f || explicitVignette > 0.005f) {
      val vignette = pipeline.combinedGrade.vignette.coerceAtLeast(explicitVignette)
      effects.add(
        ChromaticGlitchGlEffect {
          ChromaticGlitchParams(
            chromaticAberration = ca,
            glitchIntensity = glitch,
            vignette = vignette,
          )
        },
      )
    }

    return effects
  }

  private fun appendScalarBaseEffects(
    effects: MutableList<Effect>,
    stage: ColorGradeStageParams,
  ) {
    val netBrightness = stage.netBrightnessAndExposure
    if (abs(netBrightness) > 0.005f) {
      effects.add(Brightness(netBrightness))
    }
    if (abs(stage.contrast - 1.0f) > 0.005f) {
      effects.add(Contrast((stage.contrast - 1.0f).coerceIn(-1f, 1f)))
    }
    if (abs(stage.saturation - 1.0f) > 0.005f) {
      val satShift = ((stage.saturation - 1.0f) * 100f).coerceIn(-100f, 100f)
      effects.add(HslAdjustment.Builder().adjustSaturation(satShift).build())
    }
    if (abs(stage.temperature) > 0.005f || abs(stage.tint) > 0.005f) {
      val tempShift = (stage.temperature * 0.18f).coerceIn(-0.35f, 0.35f)
      val tintShift = (stage.tint * 0.16f).coerceIn(-0.32f, 0.32f)
      effects.add(
        RgbAdjustment.Builder()
          .setRedScale((1.0f + tempShift + tintShift * 0.5f).coerceIn(0.2f, 2.0f))
          .setGreenScale((1.0f - tintShift).coerceIn(0.2f, 2.0f))
          .setBlueScale((1.0f - tempShift + tintShift * 0.5f).coerceIn(0.2f, 2.0f))
          .build(),
      )
    }
  }

  private fun appendToneAndLutCubeEffect(
    effects: MutableList<Effect>,
    toneStage: ColorGradeStageParams?,
    lutStage: ColorGradeStageParams?,
  ) {
    val needsToneCube = toneStage?.hasToneWheelAdjustments == true
    val needsLutCube = lutStage?.hasLutApplication == true
    if (!needsToneCube && !needsLutCube) return

    val cube =
      ColorGradingEngine.buildStage3dLutCube(
        size = 17,
        toneStage = toneStage,
        lutStage = lutStage,
      )
    effects.add(SingleColorLut.createFromCube(cube))
  }

  fun buildDynamicColorStageUniforms(
    baseStage: ColorGradeStageParams?,
    lutStage: ColorGradeStageParams?,
    lutLookup: (LutPreset?) -> PackedLutTextureData? = { LutPresetTextureCache.getIfCached(it) },
  ): DynamicLiveColorStageUniforms {
    val s = baseStage ?: ColorGradeStageParams()
    val lutStrength =
      if (lutStage?.hasLutApplication == true) {
        lutStage.lutStrength.coerceIn(0f, 1f)
      } else {
        0f
      }
    val lutData =
      if (lutStrength > 0.005f) {
        lutLookup(lutStage?.activeLut)
      } else {
        null
      }

    fun wheelOffsets(x: Float, y: Float): Triple<Float, Float, Float> {
      val cx = x.coerceIn(-1f, 1f)
      val cy = y.coerceIn(-1f, 1f)
      val dr = (0.65f * cx + 0.35f * cy).coerceIn(-1f, 1f)
      val dg = (-0.15f * cx - 0.60f * cy).coerceIn(-1f, 1f)
      val db = (-0.65f * cx + 0.35f * cy).coerceIn(-1f, 1f)
      return Triple(dr, dg, db)
    }

    val (liftR, liftG, liftB) = wheelOffsets(s.liftX, s.liftY)
    val (gammaR, gammaG, gammaB) = wheelOffsets(s.gammaX, s.gammaY)
    val (gainR, gainG, gainB) = wheelOffsets(s.gainX, s.gainY)

    return DynamicLiveColorStageUniforms(
      exposure = s.exposure,
      brightness = s.brightness,
      contrast = s.contrast,
      temperature = s.temperature,
      tint = s.tint,
      saturation = s.saturation,
      vibrance = s.vibrance,
      whites = s.whites,
      blacks = s.blacks,
      shadows = s.shadows,
      midtones = s.midtones,
      highlights = s.highlights,
      liftR = liftR,
      liftG = liftG,
      liftB = liftB,
      gammaR = gammaR,
      gammaG = gammaG,
      gammaB = gammaB,
      gainR = gainR,
      gainG = gainG,
      gainB = gainB,
      lutStrength = lutStrength,
      lutData = lutData,
    )
  }
}

/**
 * Packed 2D tile representation (`(size * size) x size` RGBA8 bytes) of a 3D [LutPreset] cube
 * ready for non-blocking GPU upload without ARGB/BGRA endianness swapping.
 */
data class PackedLutTextureData(
  val key: String,
  val size: Int,
  val rgbaBytes: ByteArray,
) {
  val textureWidth: Int get() = size * size
  val textureHeight: Int get() = size

  fun toDirectByteBuffer(): ByteBuffer =
    ByteBuffer.allocateDirect(rgbaBytes.size).order(ByteOrder.nativeOrder()).apply {
      put(rgbaBytes)
      position(0)
    }

  override fun equals(other: Any?): Boolean =
    this === other || (other is PackedLutTextureData && key == other.key && size == other.size)

  override fun hashCode(): Int = 31 * key.hashCode() + size
}

/**
 * Thread-safe LRU cache converting [LutPreset] looks into GPU-ready [PackedLutTextureData].
 * Warm-ups execute asynchronously off the main thread so live slider drags and playback never block.
 */
object LutPresetTextureCache {
  private const val LUT_SIZE = 17
  private val lru = LruCache<String, PackedLutTextureData>(16)

  fun cacheKeyFor(preset: LutPreset): String = "${preset.id}:${preset.hashCode()}"

  fun getIfCached(preset: LutPreset?): PackedLutTextureData? {
    if (preset == null || preset.id == BuiltInLutPresets.ID_NONE) return null
    val key = cacheKeyFor(preset)
    return synchronized(lru) { lru.get(key) }
  }

  fun getOrBuild(preset: LutPreset?): PackedLutTextureData? {
    if (preset == null || preset.id == BuiltInLutPresets.ID_NONE) return null
    val key = cacheKeyFor(preset)
    synchronized(lru) {
      lru.get(key)?.let { return it }
    }
    val fullStage =
      ColorGradeStageParams(
        lutStrength = 1.0f,
        activeLut = preset,
      )
    val cube =
      ColorGradingEngine.buildStage3dLutCube(
        size = LUT_SIZE,
        toneStage = null,
        lutStage = fullStage,
      )
    val width = LUT_SIZE * LUT_SIZE
    val bytes = ByteArray(width * LUT_SIZE * 4)
    for (rIdx in 0 until LUT_SIZE) {
      for (gIdx in 0 until LUT_SIZE) {
        val bArray = cube[rIdx][gIdx]
        for (bIdx in 0 until LUT_SIZE) {
          val argb = bArray[bIdx]
          val x = bIdx * LUT_SIZE + rIdx
          val y = gIdx
          val offset = (y * width + x) * 4
          bytes[offset] = ((argb shr 16) and 0xFF).toByte()
          bytes[offset + 1] = ((argb shr 8) and 0xFF).toByte()
          bytes[offset + 2] = (argb and 0xFF).toByte()
          bytes[offset + 3] = 255.toByte()
        }
      }
    }
    val packed = PackedLutTextureData(key = key, size = LUT_SIZE, rgbaBytes = bytes)
    synchronized(lru) {
      lru.put(key, packed)
    }
    return packed
  }
}

data class DynamicLiveColorStageUniforms(
  val exposure: Float = 0f,
  val brightness: Float = 0f,
  val contrast: Float = 1f,
  val temperature: Float = 0f,
  val tint: Float = 0f,
  val saturation: Float = 1f,
  val vibrance: Float = 0f,
  val whites: Float = 0f,
  val blacks: Float = 0f,
  val shadows: Float = 0f,
  val midtones: Float = 0f,
  val highlights: Float = 0f,
  val liftR: Float = 0f,
  val liftG: Float = 0f,
  val liftB: Float = 0f,
  val gammaR: Float = 0f,
  val gammaG: Float = 0f,
  val gammaB: Float = 0f,
  val gainR: Float = 0f,
  val gainG: Float = 0f,
  val gainB: Float = 0f,
  val lutStrength: Float = 0f,
  val lutData: PackedLutTextureData? = null,
) {
  val isIdentity: Boolean
    get() =
      abs(exposure) <= 0.005f &&
        abs(brightness) <= 0.005f &&
        abs(contrast - 1f) <= 0.005f &&
        abs(temperature) <= 0.005f &&
        abs(tint) <= 0.005f &&
        abs(saturation - 1f) <= 0.005f &&
        abs(vibrance) <= 0.005f &&
        abs(whites) <= 0.005f &&
        abs(blacks) <= 0.005f &&
        abs(shadows) <= 0.005f &&
        abs(midtones) <= 0.005f &&
        abs(highlights) <= 0.005f &&
        abs(liftR) <= 0.005f &&
        abs(liftG) <= 0.005f &&
        abs(liftB) <= 0.005f &&
        abs(gammaR) <= 0.005f &&
        abs(gammaG) <= 0.005f &&
        abs(gammaB) <= 0.005f &&
        abs(gainR) <= 0.005f &&
        abs(gainG) <= 0.005f &&
        abs(gainB) <= 0.005f &&
        (lutStrength <= 0.005f || lutData == null)
}

data class DynamicLiveColorFrameState(
  val bypass: Boolean = false,
  val opacity: Float = 1.0f,
  val clipStage: DynamicLiveColorStageUniforms = DynamicLiveColorStageUniforms(),
  val adjustmentStage: DynamicLiveColorStageUniforms? = null,
) {
  val isNoOp: Boolean
    get() =
      bypass ||
        (opacity >= 0.999f && clipStage.isIdentity && (adjustmentStage == null || adjustmentStage.isIdentity))
}

/**
 * Uniform-driven permanent Media3 [GlEffect] evaluating Clip + Adjustment color grading,
 * 3-way wheels, 3D LUTs, and opacity per frame without tearing down or calling
 * `ExoPlayer.setVideoEffects(...)` during playback.
 */
@OptIn(UnstableApi::class)
class DynamicLiveColorGradingGlEffect(
  private val frameStateProvider: (presentationTimeUs: Long) -> DynamicLiveColorFrameState,
) : GlEffect {

  override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
    DynamicLiveColorGradingShaderProgram(useHdr = useHdr, frameStateProvider = frameStateProvider)

  override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false
}

@OptIn(UnstableApi::class)
private class DynamicLiveColorGradingShaderProgram(
  useHdr: Boolean,
  private val frameStateProvider: (presentationTimeUs: Long) -> DynamicLiveColorFrameState,
) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity = */ 1) {

  private var width: Int = 540
  private var height: Int = 540
  private val lutTexIds = IntArray(2)
  private var lastClipLutKey: String? = null
  private var lastAdjLutKey: String? = null

  private val glProgram: GlProgram =
    try {
      GlProgram(VERTEX_SHADER_GLSL, FRAGMENT_SHADER_GLSL).apply {
        setBufferAttribute(
          "aFramePosition",
          GlUtil.getNormalizedCoordinateBounds(),
          GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
        )
      }
    } catch (e: GlUtil.GlException) {
      throw VideoFrameProcessingException(e)
    }

  init {
    GLES20.glGenTextures(2, lutTexIds, 0)
    lutTexIds.forEach { texId ->
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
  }

  override fun configure(inputWidth: Int, inputHeight: Int): Size {
    width = inputWidth.coerceAtLeast(1)
    height = inputHeight.coerceAtLeast(1)
    return Size(width, height)
  }

  private fun syncLutTextureIfNeeded(
    slotIndex: Int,
    lutData: PackedLutTextureData?,
    lastKey: String?,
  ): String? {
    if (lutData == null || lutData.key == lastKey) return lastKey
    GLES20.glActiveTexture(GLES20.GL_TEXTURE1 + slotIndex)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTexIds[slotIndex])
    GLES20.glTexImage2D(
      GLES20.GL_TEXTURE_2D,
      0,
      GLES20.GL_RGBA,
      lutData.textureWidth,
      lutData.textureHeight,
      0,
      GLES20.GL_RGBA,
      GLES20.GL_UNSIGNED_BYTE,
      lutData.toDirectByteBuffer(),
    )
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    return lutData.key
  }

  private fun bindStageUniforms(
    prefix: String,
    stage: DynamicLiveColorStageUniforms?,
    lutTexId: Int,
    lutUnit: Int,
  ) {
    val s = stage ?: DynamicLiveColorStageUniforms()
    val hasStage = stage != null && !stage.isIdentity
    val exposureGain = 2.0.pow(s.exposure.toDouble() * 0.55).toFloat()
    val tempShift = (s.temperature * 0.18f).coerceIn(-0.35f, 0.35f)
    val tintShift = (s.tint * 0.16f).coerceIn(-0.32f, 0.32f)
    val wbR = (1.0f + tempShift + tintShift * 0.5f).coerceAtLeast(0.2f)
    val wbG = (1.0f - tintShift).coerceAtLeast(0.2f)
    val wbB = (1.0f - tempShift + tintShift * 0.5f).coerceAtLeast(0.2f)
    val hasLut = hasStage && s.lutStrength > 0.005f && s.lutData != null

    glProgram.setIntUniform("${prefix}Enabled", if (hasStage) 1 else 0)
    glProgram.setFloatUniform("${prefix}ExposureGain", exposureGain)
    glProgram.setFloatUniform("${prefix}Brightness", s.brightness)
    glProgram.setFloatUniform("${prefix}Contrast", s.contrast)
    glProgram.setFloatsUniform("${prefix}WbScale", floatArrayOf(wbR, wbG, wbB))
    glProgram.setFloatUniform("${prefix}Saturation", s.saturation)
    glProgram.setFloatUniform("${prefix}Vibrance", s.vibrance)
    glProgram.setFloatUniform("${prefix}Whites", s.whites)
    glProgram.setFloatUniform("${prefix}Blacks", s.blacks)
    glProgram.setFloatUniform("${prefix}Shadows", s.shadows)
    glProgram.setFloatUniform("${prefix}Midtones", s.midtones)
    glProgram.setFloatUniform("${prefix}Highlights", s.highlights)
    glProgram.setFloatsUniform("${prefix}Lift", floatArrayOf(s.liftR, s.liftG, s.liftB))
    glProgram.setFloatsUniform("${prefix}Gamma", floatArrayOf(s.gammaR, s.gammaG, s.gammaB))
    glProgram.setFloatsUniform("${prefix}Gain", floatArrayOf(s.gainR, s.gainG, s.gainB))
    glProgram.setFloatUniform("${prefix}LutStrength", if (hasLut) s.lutStrength.coerceIn(0f, 1f) else 0f)
    glProgram.setSamplerTexIdUniform("${prefix}LutTex", lutTexId, lutUnit)
  }

  override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
    val st = frameStateProvider(presentationTimeUs)
    try {
      glProgram.use()
      glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
      if (st.isNoOp) {
        glProgram.setIntUniform("uBypass", 1)
        glProgram.setFloatUniform("uOpacity", 1.0f)
        glProgram.setIntUniform("uClipEnabled", 0)
        glProgram.setIntUniform("uAdjEnabled", 0)
      } else {
        lastClipLutKey = syncLutTextureIfNeeded(0, st.clipStage.lutData, lastClipLutKey)
        lastAdjLutKey = syncLutTextureIfNeeded(1, st.adjustmentStage?.lutData, lastAdjLutKey)
        glProgram.setIntUniform("uBypass", 0)
        glProgram.setFloatUniform("uOpacity", st.opacity.coerceIn(0.05f, 1.0f))
        bindStageUniforms("uClip", st.clipStage, lutTexIds[0], 1)
        bindStageUniforms("uAdj", st.adjustmentStage, lutTexIds[1], 2)
      }
      glProgram.bindAttributesAndUniforms()
      GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
      GlUtil.checkGlError()
    } catch (e: GlUtil.GlException) {
      throw VideoFrameProcessingException(e, presentationTimeUs)
    }
  }

  override fun release() {
    super.release()
    runCatching { GLES20.glDeleteTextures(2, lutTexIds, 0) }
    try {
      glProgram.delete()
    } catch (e: GlUtil.GlException) {
      throw VideoFrameProcessingException(e)
    }
  }

  companion object {
    private const val VERTEX_SHADER_GLSL = """
      #version 100
      attribute vec4 aFramePosition;
      varying vec2 vTexSamplingCoord;
      void main() {
        gl_Position = aFramePosition;
        vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
      }
    """

    private const val FRAGMENT_SHADER_GLSL = """
      #version 100
      precision mediump float;
      uniform sampler2D uTexSampler;
      uniform int uBypass;
      uniform float uOpacity;

      uniform int uClipEnabled;
      uniform float uClipExposureGain;
      uniform float uClipBrightness;
      uniform float uClipContrast;
      uniform vec3 uClipWbScale;
      uniform float uClipSaturation;
      uniform float uClipVibrance;
      uniform float uClipWhites;
      uniform float uClipBlacks;
      uniform float uClipShadows;
      uniform float uClipMidtones;
      uniform float uClipHighlights;
      uniform vec3 uClipLift;
      uniform vec3 uClipGamma;
      uniform vec3 uClipGain;
      uniform float uClipLutStrength;
      uniform sampler2D uClipLutTex;

      uniform int uAdjEnabled;
      uniform float uAdjExposureGain;
      uniform float uAdjBrightness;
      uniform float uAdjContrast;
      uniform vec3 uAdjWbScale;
      uniform float uAdjSaturation;
      uniform float uAdjVibrance;
      uniform float uAdjWhites;
      uniform float uAdjBlacks;
      uniform float uAdjShadows;
      uniform float uAdjMidtones;
      uniform float uAdjHighlights;
      uniform vec3 uAdjLift;
      uniform vec3 uAdjGamma;
      uniform vec3 uAdjGain;
      uniform float uAdjLutStrength;
      uniform sampler2D uAdjLutTex;

      varying vec2 vTexSamplingCoord;

      float mapToneChannel(float x, float baseLift, float baseGain, float baseGammaExp, float wLift, float wGamma, float wGain) {
        float c = clamp(x, 0.0, 1.0);
        float cLift = baseLift + wLift * 0.16;
        float cGain = max(baseGain + wGain * 0.28, 0.2);
        float cGamma = clamp(baseGammaExp * pow(2.0, -wGamma * 0.42), 0.25, 3.5);
        float lifted = clamp(c + cLift * (1.0 - c), 0.0, 1.0);
        float gained = clamp(lifted * cGain, 0.0, 1.0);
        return clamp(pow(max(gained, 0.00001), cGamma), 0.0, 1.0);
      }

      vec3 applyStageBase(
        vec3 rgb,
        float expGain,
        float brightness,
        float contrast,
        vec3 wbScale,
        float saturation,
        float vibrance,
        float whites,
        float blacks,
        float shadows,
        float midtones,
        float highlights,
        vec3 wLift,
        vec3 wGamma,
        vec3 wGain
      ) {
        vec3 c = clamp(rgb * expGain + vec3(brightness), 0.0, 1.0);
        c = clamp((c - 0.5) * contrast + 0.5, 0.0, 1.0);
        c = clamp(c * wbScale, 0.0, 1.0);

        float luma = dot(c, vec3(0.2126, 0.7152, 0.0722));
        c = clamp(mix(vec3(luma), c, saturation), 0.0, 1.0);

        if (abs(vibrance) > 0.0001) {
          float maxC = max(c.r, max(c.g, c.b));
          float minC = min(c.r, min(c.g, c.b));
          float curSat = clamp(maxC - minC, 0.0, 1.0);
          float avg = (c.r + c.g + c.b) / 3.0;
          float vFactor = vibrance * (1.0 - curSat) * 0.85;
          c = clamp(c + (c - vec3(avg)) * vFactor, 0.0, 1.0);
        }

        if (abs(blacks) > 0.0001 || abs(whites) > 0.0001) {
          float blackOffset = blacks * 0.14;
          float whiteGain = 1.0 + whites * 0.22;
          vec3 inv = vec3(1.0) - c;
          vec3 afterBlack = c + blackOffset * (inv * inv);
          vec3 shoulder = c * c;
          c = clamp(afterBlack * (vec3(1.0) + (whiteGain - 1.0) * shoulder), 0.0, 1.0);
        }

        float baseLift = shadows * 0.25;
        float baseGain = 1.0 + highlights * 0.35;
        float baseGammaExp = pow(2.0, -midtones * 0.65);
        return vec3(
          mapToneChannel(c.r, baseLift, baseGain, baseGammaExp, wLift.r, wGamma.r, wGain.r),
          mapToneChannel(c.g, baseLift, baseGain, baseGammaExp, wLift.g, wGamma.g, wGain.g),
          mapToneChannel(c.b, baseLift, baseGain, baseGammaExp, wLift.b, wGamma.b, wGain.b)
        );
      }

      vec3 sampleLut17(sampler2D lutTex, vec3 rgb) {
        float size = 17.0;
        float maxIdx = 16.0;
        float width = 289.0;
        vec3 c = clamp(rgb, 0.0, 1.0);
        float bScaled = c.b * maxIdx;
        float b0 = floor(bScaled);
        float b1 = min(b0 + 1.0, maxIdx);
        float bFrac = bScaled - b0;
        float rCoord = 0.5 + c.r * maxIdx;
        float u0 = (b0 * size + rCoord) / width;
        float u1 = (b1 * size + rCoord) / width;
        float v = (0.5 + c.g * maxIdx) / size;
        vec3 s0 = texture2D(lutTex, vec2(u0, v)).rgb;
        vec3 s1 = texture2D(lutTex, vec2(u1, v)).rgb;
        return mix(s0, s1, bFrac);
      }

      void main() {
        vec4 src = texture2D(uTexSampler, vTexSamplingCoord);
        if (uBypass == 1) {
          gl_FragColor = src;
          return;
        }
        vec3 rgb = src.rgb;
        if (uClipEnabled == 1) {
          rgb = applyStageBase(
            rgb,
            uClipExposureGain,
            uClipBrightness,
            uClipContrast,
            uClipWbScale,
            uClipSaturation,
            uClipVibrance,
            uClipWhites,
            uClipBlacks,
            uClipShadows,
            uClipMidtones,
            uClipHighlights,
            uClipLift,
            uClipGamma,
            uClipGain
          );
          if (uClipLutStrength > 0.005) {
            vec3 lutColor = sampleLut17(uClipLutTex, rgb);
            rgb = mix(rgb, lutColor, clamp(uClipLutStrength, 0.0, 1.0));
          }
        }
        if (uAdjEnabled == 1) {
          rgb = applyStageBase(
            rgb,
            uAdjExposureGain,
            uAdjBrightness,
            uAdjContrast,
            uAdjWbScale,
            uAdjSaturation,
            uAdjVibrance,
            uAdjWhites,
            uAdjBlacks,
            uAdjShadows,
            uAdjMidtones,
            uAdjHighlights,
            uAdjLift,
            uAdjGamma,
            uAdjGain
          );
          if (uAdjLutStrength > 0.005) {
            vec3 lutColor = sampleLut17(uAdjLutTex, rgb);
            rgb = mix(rgb, lutColor, clamp(uAdjLutStrength, 0.0, 1.0));
          }
        }
        rgb = clamp(rgb * uOpacity, 0.0, 1.0);
        gl_FragColor = vec4(rgb, src.a);
      }
    """
  }
}
