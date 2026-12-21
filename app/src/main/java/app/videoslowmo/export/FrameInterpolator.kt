package app.videoslowmo.export

import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import app.videoslowmo.model.Motion
import app.videoslowmo.model.MotionModes
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * GPU frame blending with optional ghost reduction.
 *
 * Two consecutive decoded source frames are kept as plain RGBA textures (prev / next) with mip maps.
 * For any output frame that falls between them, [render] draws a cross-fade of the two, optionally with
 * the ghosting reduced:
 *
 * A cross-fade of misaligned frames doubles everything that moved. Footage panned with a subject moves in
 * a few distinct ways (the subject is locked to the camera, the background slides past, nearer objects slide
 * past faster), so for each frame pair this
 *
 *  1. estimates a coarse motion field with a three-level coarse-to-fine block search,
 *  2. reduces it to the two or three dominant whole-frame motions ([MotionModes]),
 *  3. works out, on a coarse grid, which of those motions (or none) best explains each area, and
 *  4. cross-fades each area along its own motion, so the content lines up instead of doubling.
 *
 * Areas where no candidate motion lines the frames up fade back to a plain cross-fade, and because there
 * are only a handful of whole-layer motions rather than a vector per pixel, it cannot tear or smear.
 * Steps 1-3 run once per frame pair and are shared by every in-between frame, which also keeps the
 * layer choice steady from one output frame to the next (no flicker).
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
    private val levelRadius = intArrayOf(6, 3, 3)
    private val flowW = IntArray(LEVELS) { max(1, width shr levelLod[it]) }
    private val flowH = IntArray(LEVELS) { max(1, height shr levelLod[it]) }
    private val flowTex = IntArray(LEVELS)
    private val flowFbo = IntArray(LEVELS)

    /** Flow is stored as 16-bit fixed point across two 8-bit channels over +/- this many pixels. */
    private val maxFlow = 10f * (1 shl topLod)

    /** Per-area weights of each candidate motion (RGB) and of the plain-cross-fade fallback (A). */
    private val weightTex = IntArray(1)
    private val weightFbo = IntArray(1)

    /** Candidate motions for the current frame pair: (0,0) first, then up to two dominant ones. */
    private val candidates = FloatArray(6)
    private var candidateCount = 1

    /** Pixel sizes in the motion search scale with the frame (tuned on 960 px wide footage). */
    private val unit = max(width, height) / 960f

    private val copyProgram: Program
    private val flowProgram: Program
    private val layerProgram: Program
    private val interpProgram: Program

    private var prevIdx = 0
    private var nextIdx = 0
    private var layersValid = false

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
        createTarget(flowW[LEVELS - 1], flowH[LEVELS - 1], GLES20.GL_LINEAR, weightTex, weightFbo, 0)

        copyProgram = Program(VERTEX, COPY_FRAGMENT)
        flowProgram = Program(VERTEX, FLOW_FRAGMENT)
        layerProgram = Program(VERTEX, LAYER_FRAGMENT)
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
        layersValid = false
    }

    /**
     * Draws the frame at [alpha] (0 = prev, 1 = next) into the currently bound window surface
     * (the encoder input). [reduceGhosting] aligns the cross-fade to the dominant motions.
     */
    fun render(alpha: Float, reduceGhosting: Boolean) {
        val layered = reduceGhosting && prevIdx != nextIdx && alpha > 0.001f && alpha < 0.999f
        if (layered) ensureLayers()

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, width, height)
        interpProgram.use()
        bind2D(0, tex[prevIdx])
        bind2D(1, tex[nextIdx])
        bind2D(2, weightTex[0])
        GLES20.glUniform1i(interpProgram.loc("uPrev"), 0)
        GLES20.glUniform1i(interpProgram.loc("uNext"), 1)
        GLES20.glUniform1i(interpProgram.loc("uWeights"), 2)
        GLES20.glUniform1f(interpProgram.loc("uAlpha"), alpha)
        GLES20.glUniform1i(interpProgram.loc("uMode"), if (layered) 1 else 0)
        GLES20.glUniform2f(interpProgram.loc("uTexel"), 1f / width, 1f / height)
        GLES20.glUniform2fv(interpProgram.loc("uCand"), 3, candidates, 0)
        GLES20.glUniform1i(interpProgram.loc("uCount"), candidateCount)
        GLES20.glUniformMatrix4fv(interpProgram.loc("uTexMatrix"), 1, false, identity, 0)
        drawQuad()
    }

    fun release() {
        GLES20.glDeleteTextures(1, intArrayOf(extTexId), 0)
        GLES20.glDeleteTextures(2, tex, 0)
        GLES20.glDeleteTextures(LEVELS, flowTex, 0)
        GLES20.glDeleteTextures(1, weightTex, 0)
        GLES20.glDeleteFramebuffers(2, fbo, 0)
        GLES20.glDeleteFramebuffers(LEVELS, flowFbo, 0)
        GLES20.glDeleteFramebuffers(1, weightFbo, 0)
        copyProgram.release()
        flowProgram.release()
        layerProgram.release()
        interpProgram.release()
    }

    // ---------------------------------------------------------------------------------------

    /** Per frame pair: coarse motion search, pick the dominant motions, build the per-area layer weights. */
    private fun ensureLayers() {
        if (layersValid) return
        for (level in 0 until LEVELS) runFlowPass(level)

        val motions = readDominantMotions()
        candidateCount = 1 + motions.size
        candidates.fill(0f) // candidate 0 is always "no motion"
        motions.forEachIndexed { i, m ->
            candidates[2 * (i + 1)] = m.dx
            candidates[2 * (i + 1) + 1] = m.dy
        }
        runLayerPass()

        // Bound GPU work per frame pair so a slow device never trips the driver watchdog.
        GLES20.glFinish()
        layersValid = true
    }

    /** Reads the finest flow level back (a few tens of KB) and reduces it to its dominant motions. */
    private fun readDominantMotions(): List<Motion> {
        val last = LEVELS - 1
        val w = flowW[last]
        val h = flowH[last]
        val pixels = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, flowFbo[last])
        GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)

        val fx = FloatArray(w * h)
        val fy = FloatArray(w * h)
        for (i in 0 until w * h) {
            val o = i * 4
            val qx = ((pixels.get(o).toInt() and 0xFF) shl 8) or (pixels.get(o + 1).toInt() and 0xFF)
            val qy = ((pixels.get(o + 2).toInt() and 0xFF) shl 8) or (pixels.get(o + 3).toInt() and 0xFF)
            fx[i] = (qx / 65535f - 0.5f) * 2f * maxFlow
            fy[i] = (qy / 65535f - 0.5f) * 2f * maxFlow
        }
        return MotionModes.dominant(fx, fy, binPx = 6f * unit, minSepPx = 18f * unit, maxModes = 2)
    }

    private fun runLayerPass() {
        val last = LEVELS - 1
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, weightFbo[0])
        GLES20.glViewport(0, 0, flowW[last], flowH[last])
        layerProgram.use()
        bind2D(0, tex[prevIdx])
        bind2D(1, tex[nextIdx])
        GLES20.glUniform1i(layerProgram.loc("uPrev"), 0)
        GLES20.glUniform1i(layerProgram.loc("uNext"), 1)
        GLES20.glUniform2f(layerProgram.loc("uTexel"), 1f / width, 1f / height)
        GLES20.glUniform2fv(layerProgram.loc("uCand"), 3, candidates, 0)
        GLES20.glUniform1i(layerProgram.loc("uCount"), candidateCount)
        GLES20.glUniformMatrix4fv(layerProgram.loc("uTexMatrix"), 1, false, identity, 0)
        drawQuad()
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
        const val LEVELS = 3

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

        /**
         * For every texel of a coarse grid, scores each candidate motion d by how well prev(c - d/2) and
         * next(c + d/2) agree (mean luminance difference over a 5x5 patch of a blurred copy), and turns the
         * scores into soft weights. The alpha channel says how unreliable the best candidate still is
         * (0 = trust the layers, 1 = use a plain cross-fade). Computed once per frame pair, at the temporal
         * midpoint, and shared by all the in-between frames.
         */
        const val LAYER_FRAGMENT = """#version 300 es
precision highp float;
precision highp sampler2D;
uniform sampler2D uPrev;
uniform sampler2D uNext;
uniform vec2 uTexel;
uniform vec2 uCand[3];
uniform int uCount;
in vec2 vTex;
out vec4 outColor;

float luma(vec3 c) {
    return dot(c, vec3(0.299, 0.587, 0.114));
}

void main() {
    float err[3];
    err[0] = 1000.0;
    err[1] = 1000.0;
    err[2] = 1000.0;
    float best = 1000.0;
    for (int k = 0; k < 3; k++) {
        if (k >= uCount) {
            break;
        }
        vec2 d = uCand[k];
        float e = 0.0;
        for (int ty = 0; ty < 5; ty++) {
            for (int tx = 0; tx < 5; tx++) {
                vec2 off = (vec2(float(tx), float(ty)) - 2.0) * 4.0;
                vec2 pa = vTex + (off - 0.5 * d) * uTexel;
                vec2 pb = vTex + (off + 0.5 * d) * uTexel;
                e += abs(luma(textureLod(uPrev, pa, 1.0).rgb) - luma(textureLod(uNext, pb, 1.0).rgb));
            }
        }
        e /= 25.0;
        err[k] = e;
        best = min(best, e);
    }
    vec3 w = vec3(0.0);
    float sum = 0.0;
    for (int k = 0; k < 3; k++) {
        if (k >= uCount) {
            break;
        }
        float wk = exp(-(err[k] - best) / 0.02);
        w[k] = wk;
        sum += wk;
    }
    w /= sum;
    outColor = vec4(w, smoothstep(0.05, 0.14, best));
}
"""

        /**
         * Mode 0: plain cross-fade. Mode 1: cross-fade each area along its best-fitting candidate motion
         * (frames shifted by -alpha*d and +(1-alpha)*d so they meet at the output time), blended back
         * towards the plain cross-fade where no candidate fit.
         */
        const val INTERP_FRAGMENT = """#version 300 es
precision highp float;
precision highp sampler2D;
uniform sampler2D uPrev;
uniform sampler2D uNext;
uniform sampler2D uWeights;
uniform float uAlpha;
uniform int uMode;
uniform vec2 uTexel;
uniform vec2 uCand[3];
uniform int uCount;
in vec2 vTex;
out vec4 outColor;

void main() {
    vec4 a = textureLod(uPrev, vTex, 0.0);
    vec4 b = textureLod(uNext, vTex, 0.0);
    vec4 blend = mix(a, b, uAlpha);
    if (uMode == 0) {
        outColor = vec4(blend.rgb, 1.0);
        return;
    }
    vec4 wt = texture(uWeights, vTex);
    vec3 acc = vec3(0.0);
    float sum = 0.0;
    for (int k = 0; k < 3; k++) {
        if (k >= uCount) {
            break;
        }
        vec2 d = uCand[k] * uTexel;
        vec3 wa = textureLod(uPrev, vTex - uAlpha * d, 0.0).rgb;
        vec3 wb = textureLod(uNext, vTex + (1.0 - uAlpha) * d, 0.0).rgb;
        acc += wt[k] * mix(wa, wb, uAlpha);
        sum += wt[k];
    }
    acc /= max(sum, 0.001);
    outColor = vec4(mix(acc, blend.rgb, wt.a), 1.0);
}
"""
    }
}
