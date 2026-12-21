package app.videoslowmo.export

import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * GPU frame interpolation.
 *
 * Two consecutive decoded source frames are kept as plain RGBA textures (prev / next) with mip maps.
 * For any output frame that falls between them, [render] draws either
 *
 *  - a crossfade (BLEND), or
 *  - motion-compensated interpolation (SMART).
 *
 * SMART estimates a dense motion field between prev and next with a coarse-to-fine pyramid of
 * symmetric block matching: four levels, each half the resolution of the next, the coarsest searching
 * about +/-10% of the frame so the fast camera pans typical of following a horse are handled, and each
 * finer level refining the one above. The motion field is computed once per frame pair and re-used for
 * every in-between frame. Each output pixel then samples prev and next along that motion. Where the two
 * warped samples still disagree (occlusions, parallax, repeating textures such as fence slats) the
 * result fades back to a plain crossfade, so the worst case is the BLEND look rather than tearing.
 *
 * All GL calls must run on the thread that owns the EGL context.
 */
internal class FrameInterpolator(private val width: Int, private val height: Int) {

    /** Texture id the decoder's SurfaceTexture must be attached to. */
    val extTexId: Int

    private val tex = IntArray(2)
    private val fbo = IntArray(2)

    /** Pyramid: level 0 is the coarsest. Level n works on mip level [levelLod]`[n]` of the frames. */
    private val topLod = ln(max(width, height) / 60.0).div(ln(2.0)).roundToInt().coerceIn(3, 7)
    private val levelLod = IntArray(LEVELS) { topLod - it }
    private val levelRadius = intArrayOf(6, 3, 3, 2)
    private val flowW = IntArray(LEVELS) { max(1, width shr levelLod[it]) }
    private val flowH = IntArray(LEVELS) { max(1, height shr levelLod[it]) }
    private val flowTex = IntArray(LEVELS)
    private val flowFbo = IntArray(LEVELS)

    /** Flow is stored as 16-bit fixed point across two 8-bit channels over +/- this many pixels. */
    private val maxFlow = 10f * (1 shl topLod)

    private val copyProgram: Program
    private val flowProgram: Program
    private val interpProgram: Program

    private var prevIdx = 0
    private var nextIdx = 0
    private var flowValid = false

    private val quad: FloatBuffer =
        ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f))
            position(0)
        }
    private val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

    init {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        extTexId = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, extTexId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        // Frame textures are mip-mapped: the matching levels sample blurred copies of the frames.
        for (i in 0..1) createTarget(width, height, GLES20.GL_LINEAR_MIPMAP_LINEAR, tex, fbo, i)
        // Flow textures are read with texelFetch + manual interpolation (the values are packed), so NEAREST.
        for (i in 0 until LEVELS) createTarget(flowW[i], flowH[i], GLES20.GL_NEAREST, flowTex, flowFbo, i)

        copyProgram = Program(VERTEX, COPY_FRAGMENT)
        flowProgram = Program(VERTEX, FLOW_FRAGMENT)
        interpProgram = Program(VERTEX, INTERP_FRAGMENT)
    }

    /**
     * Copies the frame currently latched in the SurfaceTexture into the next slot, shifting the
     * previous "next" frame into the "prev" slot. [first] must be true for the very first frame.
     */
    fun capture(texMatrix: FloatArray, first: Boolean) {
        if (!first) {
            prevIdx = nextIdx
            nextIdx = 1 - nextIdx
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[nextIdx])
        GLES20.glViewport(0, 0, width, height)
        copyProgram.use()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, extTexId)
        GLES20.glUniform1i(copyProgram.loc("uTex"), 0)
        GLES20.glUniformMatrix4fv(copyProgram.loc("uTexMatrix"), 1, false, texMatrix, 0)
        drawQuad()

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[nextIdx])
        GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)

        if (first) prevIdx = nextIdx
        flowValid = false
    }

    /**
     * Draws the frame at [alpha] (0 = prev, 1 = next) into the currently bound window surface
     * (the encoder input). [smart] selects motion-compensated interpolation.
     */
    fun render(alpha: Float, smart: Boolean) {
        val useFlow = smart && prevIdx != nextIdx && alpha > 0.001f && alpha < 0.999f
        if (useFlow) ensureFlow()

        val last = LEVELS - 1
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, width, height)
        interpProgram.use()
        bind2D(0, tex[prevIdx])
        bind2D(1, tex[nextIdx])
        bind2D(2, flowTex[last])
        GLES20.glUniform1i(interpProgram.loc("uPrev"), 0)
        GLES20.glUniform1i(interpProgram.loc("uNext"), 1)
        GLES20.glUniform1i(interpProgram.loc("uFlow"), 2)
        GLES20.glUniform1f(interpProgram.loc("uAlpha"), alpha)
        GLES20.glUniform1i(interpProgram.loc("uMode"), if (useFlow) 1 else 0)
        GLES20.glUniform2f(interpProgram.loc("uTexel"), 1f / width, 1f / height)
        GLES20.glUniform2f(interpProgram.loc("uFlowSize"), flowW[last].toFloat(), flowH[last].toFloat())
        GLES20.glUniform1f(interpProgram.loc("uMaxFlow"), maxFlow)
        GLES20.glUniformMatrix4fv(interpProgram.loc("uTexMatrix"), 1, false, identity, 0)
        drawQuad()
    }

    fun release() {
        GLES20.glDeleteTextures(1, intArrayOf(extTexId), 0)
        GLES20.glDeleteTextures(2, tex, 0)
        GLES20.glDeleteTextures(LEVELS, flowTex, 0)
        GLES20.glDeleteFramebuffers(2, fbo, 0)
        GLES20.glDeleteFramebuffers(LEVELS, flowFbo, 0)
        copyProgram.release()
        flowProgram.release()
        interpProgram.release()
    }

    // ---------------------------------------------------------------------------------------

    private fun ensureFlow() {
        if (flowValid) return
        for (level in 0 until LEVELS) runFlowPass(level)
        // Bound GPU work per frame pair so a slow device never trips the driver watchdog.
        GLES20.glFinish()
        flowValid = true
    }

    private fun runFlowPass(level: Int) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, flowFbo[level])
        GLES20.glViewport(0, 0, flowW[level], flowH[level])
        flowProgram.use()
        bind2D(0, tex[prevIdx])
        bind2D(1, tex[nextIdx])
        // The first level has no coarser level to refine; bind any other flow texture so the sampler is valid.
        val baseLevel = if (level == 0) 1 else level - 1
        bind2D(2, flowTex[baseLevel])
        GLES20.glUniform1i(flowProgram.loc("uPrev"), 0)
        GLES20.glUniform1i(flowProgram.loc("uNext"), 1)
        GLES20.glUniform1i(flowProgram.loc("uBase"), 2)
        GLES20.glUniform2f(flowProgram.loc("uTexel"), 1f / width, 1f / height)
        GLES20.glUniform2f(
            flowProgram.loc("uBaseSize"), flowW[baseLevel].toFloat(), flowH[baseLevel].toFloat(),
        )
        GLES20.glUniform1i(flowProgram.loc("uUseBase"), if (level == 0) 0 else 1)
        GLES20.glUniform1f(flowProgram.loc("uLod"), levelLod[level].toFloat())
        GLES20.glUniform1f(flowProgram.loc("uStepPx"), (1 shl levelLod[level]).toFloat())
        GLES20.glUniform1i(flowProgram.loc("uRadius"), levelRadius[level])
        GLES20.glUniform1f(flowProgram.loc("uMaxFlow"), maxFlow)
        GLES20.glUniformMatrix4fv(flowProgram.loc("uTexMatrix"), 1, false, identity, 0)
        drawQuad()
    }

    private fun bind2D(unit: Int, texture: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
    }

    private fun drawQuad() {
        quad.position(0)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(0)
        quad.position(2)
        GLES20.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(1)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(0)
        GLES20.glDisableVertexAttribArray(1)
    }

    private fun createTarget(w: Int, h: Int, minFilter: Int, texOut: IntArray, fboOut: IntArray, i: Int) {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
        )
        val magFilter = if (minFilter == GLES20.GL_NEAREST) GLES20.GL_NEAREST else GLES20.GL_LINEAR
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, minFilter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, magFilter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val f = IntArray(1)
        GLES20.glGenFramebuffers(1, f, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0])
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, t[0], 0,
        )
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        check(status == GLES20.GL_FRAMEBUFFER_COMPLETE) { "Framebuffer incomplete: 0x${status.toString(16)}" }
        texOut[i] = t[0]
        fboOut[i] = f[0]
    }

    /** A linked GLSL program with cached uniform lookups. */
    private class Program(vertexSrc: String, fragmentSrc: String) {
        private val id: Int
        private val locations = HashMap<String, Int>()

        init {
            val vs = compile(GLES20.GL_VERTEX_SHADER, vertexSrc)
            val fs = compile(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
            id = GLES20.glCreateProgram()
            GLES20.glAttachShader(id, vs)
            GLES20.glAttachShader(id, fs)
            GLES20.glLinkProgram(id)
            val status = IntArray(1)
            GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, status, 0)
            check(status[0] == GLES20.GL_TRUE) { "Shader link failed: ${GLES20.glGetProgramInfoLog(id)}" }
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
        }

        fun use() = GLES20.glUseProgram(id)

        fun loc(name: String): Int = locations.getOrPut(name) { GLES20.glGetUniformLocation(id, name) }

        fun release() = GLES20.glDeleteProgram(id)

        private fun compile(type: Int, src: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, src)
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            check(status[0] == GLES20.GL_TRUE) { "Shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}" }
            return shader
        }
    }

    private companion object {
        const val LEVELS = 4

        const val VERTEX = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aTex;
uniform mat4 uTexMatrix;
out vec2 vTex;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vTex = (uTexMatrix * vec4(aTex, 0.0, 1.0)).xy;
}
"""

        /** Latches the decoder's external texture into a regular RGBA texture. */
        const val COPY_FRAGMENT = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES uTex;
in vec2 vTex;
out vec4 outColor;
void main() {
    outColor = texture(uTex, vTex);
}
"""

        /**
         * One level of the coarse-to-fine motion search. Each output texel is a block at mip level uLod
         * (so one texel = uStepPx full-resolution pixels). For every candidate displacement d, around the
         * (upsampled) estimate from the coarser level, the shader compares prev(c - d/2) with next(c + d/2)
         * over a 5x5 texel patch of luminance, and keeps the best. The result is packed as 16-bit fixed
         * point (high byte, low byte) for x in RG and y in BA, in full-resolution pixels over +/-uMaxFlow.
         */
        const val FLOW_FRAGMENT = """#version 300 es
precision highp float;
precision highp sampler2D;
uniform sampler2D uPrev;
uniform sampler2D uNext;
uniform sampler2D uBase;
uniform vec2 uTexel;
uniform vec2 uBaseSize;
uniform int uUseBase;
uniform float uLod;
uniform float uStepPx;
uniform int uRadius;
uniform float uMaxFlow;
in vec2 vTex;
out vec4 outColor;

float luma(vec3 c) {
    return dot(c, vec3(0.299, 0.587, 0.114));
}

vec2 decodeFlow(vec4 c) {
    vec4 b = floor(c * 255.0 + 0.5);
    vec2 q = vec2(b.r * 256.0 + b.g, b.b * 256.0 + b.a);
    return (q / 65535.0 - 0.5) * 2.0 * uMaxFlow;
}

vec2 sampleBase(vec2 uv) {
    vec2 p = uv * uBaseSize - 0.5;
    vec2 i0 = floor(p);
    vec2 f = p - i0;
    ivec2 hi = ivec2(uBaseSize) - 1;
    ivec2 a = clamp(ivec2(i0), ivec2(0), hi);
    ivec2 b = clamp(ivec2(i0) + 1, ivec2(0), hi);
    vec2 v00 = decodeFlow(texelFetch(uBase, ivec2(a.x, a.y), 0));
    vec2 v10 = decodeFlow(texelFetch(uBase, ivec2(b.x, a.y), 0));
    vec2 v01 = decodeFlow(texelFetch(uBase, ivec2(a.x, b.y), 0));
    vec2 v11 = decodeFlow(texelFetch(uBase, ivec2(b.x, b.y), 0));
    return mix(mix(v00, v10, f.x), mix(v01, v11, f.x), f.y);
}

void main() {
    vec2 base = vec2(0.0);
    if (uUseBase == 1) {
        base = sampleBase(vTex);
    }
    float best = 1e9;
    vec2 bestD = base;
    for (int j = -uRadius; j <= uRadius; j++) {
        for (int i = -uRadius; i <= uRadius; i++) {
            vec2 d = base + vec2(float(i), float(j)) * uStepPx;
            float cost = 0.0;
            for (int ty = 0; ty < 5; ty++) {
                for (int tx = 0; tx < 5; tx++) {
                    vec2 off = (vec2(float(tx), float(ty)) - 2.0) * uStepPx;
                    vec2 pa = vTex + (off - 0.5 * d) * uTexel;
                    vec2 pb = vTex + (off + 0.5 * d) * uTexel;
                    cost += abs(luma(textureLod(uPrev, pa, uLod).rgb) - luma(textureLod(uNext, pb, uLod).rgb));
                }
            }
            // Mean patch error plus a mild preference for staying close to the coarser estimate.
            cost = cost / 25.0 + 0.002 * length(vec2(float(i), float(j)));
            if (cost < best) {
                best = cost;
                bestD = d;
            }
        }
    }
    vec2 v = clamp(bestD / uMaxFlow * 0.5 + 0.5, 0.0, 1.0);
    vec2 q = floor(v * 65535.0 + 0.5);
    outColor = vec4(floor(q.x / 256.0), mod(q.x, 256.0), floor(q.y / 256.0), mod(q.y, 256.0)) / 255.0;
}
"""

        /** Mode 0: crossfade. Mode 1: motion-compensated, fading back to a crossfade where unreliable. */
        const val INTERP_FRAGMENT = """#version 300 es
precision highp float;
precision highp sampler2D;
uniform sampler2D uPrev;
uniform sampler2D uNext;
uniform sampler2D uFlow;
uniform float uAlpha;
uniform int uMode;
uniform vec2 uTexel;
uniform vec2 uFlowSize;
uniform float uMaxFlow;
in vec2 vTex;
out vec4 outColor;

float luma(vec3 c) {
    return dot(c, vec3(0.299, 0.587, 0.114));
}

vec2 decodeFlow(vec4 c) {
    vec4 b = floor(c * 255.0 + 0.5);
    vec2 q = vec2(b.r * 256.0 + b.g, b.b * 256.0 + b.a);
    return (q / 65535.0 - 0.5) * 2.0 * uMaxFlow;
}

vec2 sampleFlow(vec2 uv) {
    vec2 p = uv * uFlowSize - 0.5;
    vec2 i0 = floor(p);
    vec2 f = p - i0;
    ivec2 hi = ivec2(uFlowSize) - 1;
    ivec2 a = clamp(ivec2(i0), ivec2(0), hi);
    ivec2 b = clamp(ivec2(i0) + 1, ivec2(0), hi);
    vec2 v00 = decodeFlow(texelFetch(uFlow, ivec2(a.x, a.y), 0));
    vec2 v10 = decodeFlow(texelFetch(uFlow, ivec2(b.x, a.y), 0));
    vec2 v01 = decodeFlow(texelFetch(uFlow, ivec2(a.x, b.y), 0));
    vec2 v11 = decodeFlow(texelFetch(uFlow, ivec2(b.x, b.y), 0));
    return mix(mix(v00, v10, f.x), mix(v01, v11, f.x), f.y);
}

void main() {
    vec4 a = textureLod(uPrev, vTex, 0.0);
    vec4 b = textureLod(uNext, vTex, 0.0);
    vec4 blend = mix(a, b, uAlpha);
    if (uMode == 0) {
        outColor = vec4(blend.rgb, 1.0);
        return;
    }
    vec2 f = sampleFlow(vTex) * uTexel;
    vec2 pa = vTex - uAlpha * f;
    vec2 pb = vTex + (1.0 - uAlpha) * f;
    vec4 warped = mix(textureLod(uPrev, pa, 0.0), textureLod(uNext, pb, 0.0), uAlpha);
    // Reliability is judged on blurred copies so single-pixel noise on fine texture doesn't flicker.
    float disagree = abs(luma(textureLod(uPrev, pa, 2.0).rgb) - luma(textureLod(uNext, pb, 2.0).rgb));
    float w = smoothstep(0.04, 0.12, disagree);
    outColor = vec4(mix(warped, blend, w).rgb, 1.0);
}
"""
    }
}
