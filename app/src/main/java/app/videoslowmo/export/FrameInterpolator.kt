package app.videoslowmo.export

import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max

/**
 * GPU frame interpolation.
 *
 * Two consecutive decoded source frames are kept as plain RGBA textures (prev / next). For any
 * output frame that falls between them, [render] draws either
 *
 *  - a crossfade (BLEND), or
 *  - motion-compensated interpolation (SMART): a coarse-to-fine block-matching pass estimates a
 *    motion field between prev and next (computed once per frame pair and re-used for every
 *    in-between frame), then each output pixel samples prev and next along that motion, falling
 *    back to the nearest source frame where the two warped samples disagree (occlusions, motion
 *    beyond the search range) so it degrades to judder rather than ghosting.
 *
 * All GL calls must run on the thread that owns the EGL context.
 */
internal class FrameInterpolator(private val width: Int, private val height: Int) {

    /** Texture id the decoder's SurfaceTexture must be attached to. */
    val extTexId: Int

    private val tex = IntArray(2)
    private val fbo = IntArray(2)
    private val flowTex = IntArray(2)
    private val flowFbo = IntArray(2)
    private val lowW = max(16, width / 8)
    private val lowH = max(16, height / 8)

    private val copyProgram: Program
    private val flowProgram: Program
    private val interpProgram: Program

    private var prevIdx = 0
    private var nextIdx = 0
    private var flowValid = false

    /** Resolution-relative scale so search ranges are the same fraction of the frame at any size. */
    private val scale = max(width, height) / 1920f
    private val maxFlow = 64f * scale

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

        for (i in 0..1) createTarget(width, height, tex, fbo, i)
        for (i in 0..1) createTarget(lowW, lowH, flowTex, flowFbo, i)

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

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, width, height)
        interpProgram.use()
        bind2D(0, tex[prevIdx])
        bind2D(1, tex[nextIdx])
        bind2D(2, flowTex[1])
        GLES20.glUniform1i(interpProgram.loc("uPrev"), 0)
        GLES20.glUniform1i(interpProgram.loc("uNext"), 1)
        GLES20.glUniform1i(interpProgram.loc("uFlow"), 2)
        GLES20.glUniform1f(interpProgram.loc("uAlpha"), alpha)
        GLES20.glUniform1i(interpProgram.loc("uMode"), if (useFlow) 1 else 0)
        GLES20.glUniform2f(interpProgram.loc("uTexel"), 1f / width, 1f / height)
        GLES20.glUniform1f(interpProgram.loc("uMaxFlow"), maxFlow)
        GLES20.glUniformMatrix4fv(interpProgram.loc("uTexMatrix"), 1, false, identity, 0)
        drawQuad()
    }

    fun release() {
        GLES20.glDeleteTextures(1, intArrayOf(extTexId), 0)
        GLES20.glDeleteTextures(2, tex, 0)
        GLES20.glDeleteTextures(2, flowTex, 0)
        GLES20.glDeleteFramebuffers(2, fbo, 0)
        GLES20.glDeleteFramebuffers(2, flowFbo, 0)
        copyProgram.release()
        flowProgram.release()
        interpProgram.release()
    }

    // ---------------------------------------------------------------------------------------

    private fun ensureFlow() {
        if (flowValid) return
        // Coarse pass: +/-48 px (at 1080p) in 8 px steps.
        runFlowPass(dst = 0, radius = 6, stepPx = 8f * scale, useBase = false, baseTex = flowTex[1])
        // Refinement pass around the coarse result: +/-6 px in 2 px steps.
        runFlowPass(dst = 1, radius = 3, stepPx = 2f * scale, useBase = true, baseTex = flowTex[0])
        // Bound GPU work per frame pair so a slow device never trips the driver watchdog.
        GLES20.glFinish()
        flowValid = true
    }

    private fun runFlowPass(dst: Int, radius: Int, stepPx: Float, useBase: Boolean, baseTex: Int) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, flowFbo[dst])
        GLES20.glViewport(0, 0, lowW, lowH)
        flowProgram.use()
        bind2D(0, tex[prevIdx])
        bind2D(1, tex[nextIdx])
        bind2D(2, baseTex)
        GLES20.glUniform1i(flowProgram.loc("uPrev"), 0)
        GLES20.glUniform1i(flowProgram.loc("uNext"), 1)
        GLES20.glUniform1i(flowProgram.loc("uBase"), 2)
        GLES20.glUniform2f(flowProgram.loc("uTexel"), 1f / width, 1f / height)
        GLES20.glUniform1f(flowProgram.loc("uScale"), scale)
        GLES20.glUniform1f(flowProgram.loc("uMaxFlow"), maxFlow)
        GLES20.glUniform1i(flowProgram.loc("uRadius"), radius)
        GLES20.glUniform1f(flowProgram.loc("uStep"), stepPx)
        GLES20.glUniform1i(flowProgram.loc("uUseBase"), if (useBase) 1 else 0)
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

    private fun createTarget(w: Int, h: Int, texOut: IntArray, fboOut: IntArray, i: Int) {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
        )
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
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
         * Symmetric block matching. For every texel of the low-resolution flow target, finds the
         * displacement d for which prev(c - d/2) best matches next(c + d/2), using a 4x4 tap
         * luminance patch. Flow is stored in RG as d / maxFlow * 0.5 + 0.5 (pixel units).
         * The second pass refines around the coarse result read from uBase.
         */
        const val FLOW_FRAGMENT = """#version 300 es
precision highp float;
precision highp sampler2D;
uniform sampler2D uPrev;
uniform sampler2D uNext;
uniform sampler2D uBase;
uniform vec2 uTexel;
uniform float uScale;
uniform float uMaxFlow;
uniform int uRadius;
uniform float uStep;
uniform int uUseBase;
in vec2 vTex;
out vec4 outColor;

float luma(vec3 c) {
    return dot(c, vec3(0.299, 0.587, 0.114));
}

void main() {
    vec2 base = vec2(0.0);
    if (uUseBase == 1) {
        base = (texture(uBase, vTex).rg - 0.5) * 2.0 * uMaxFlow;
    }
    float spacing = 2.0 * uScale;
    float best = 1e9;
    vec2 bestD = base;
    for (int j = -uRadius; j <= uRadius; j++) {
        for (int i = -uRadius; i <= uRadius; i++) {
            vec2 d = base + vec2(float(i), float(j)) * uStep;
            float cost = 0.0;
            for (int ty = 0; ty < 4; ty++) {
                for (int tx = 0; tx < 4; tx++) {
                    vec2 off = (vec2(float(tx), float(ty)) - 1.5) * spacing;
                    vec2 pa = vTex + (off - 0.5 * d) * uTexel;
                    vec2 pb = vTex + (off + 0.5 * d) * uTexel;
                    cost += abs(luma(texture(uPrev, pa).rgb) - luma(texture(uNext, pb).rgb));
                }
            }
            // Mild preference for small motion so flat regions do not pick random vectors.
            cost += 0.003 * length(d) / uScale;
            if (cost < best) {
                best = cost;
                bestD = d;
            }
        }
    }
    bestD = clamp(bestD, vec2(-uMaxFlow), vec2(uMaxFlow));
    outColor = vec4(bestD / uMaxFlow * 0.5 + 0.5, 0.0, 1.0);
}
"""

        /** Mode 0: crossfade. Mode 1: motion-compensated with fallback to the nearest frame. */
        const val INTERP_FRAGMENT = """#version 300 es
precision highp float;
precision highp sampler2D;
uniform sampler2D uPrev;
uniform sampler2D uNext;
uniform sampler2D uFlow;
uniform float uAlpha;
uniform int uMode;
uniform vec2 uTexel;
uniform float uMaxFlow;
in vec2 vTex;
out vec4 outColor;

float luma(vec3 c) {
    return dot(c, vec3(0.299, 0.587, 0.114));
}

void main() {
    vec4 a = texture(uPrev, vTex);
    vec4 b = texture(uNext, vTex);
    if (uMode == 0) {
        outColor = vec4(mix(a, b, uAlpha).rgb, 1.0);
        return;
    }
    vec2 f = (texture(uFlow, vTex).rg - 0.5) * 2.0 * uMaxFlow * uTexel;
    vec4 wa = texture(uPrev, vTex - uAlpha * f);
    vec4 wb = texture(uNext, vTex + (1.0 - uAlpha) * f);
    vec4 warped = mix(wa, wb, uAlpha);
    vec4 nearest = uAlpha < 0.5 ? a : b;
    float disagree = abs(luma(wa.rgb) - luma(wb.rgb));
    float w = smoothstep(0.10, 0.30, disagree);
    outColor = vec4(mix(warped, nearest, w).rgb, 1.0);
}
"""
    }
}
