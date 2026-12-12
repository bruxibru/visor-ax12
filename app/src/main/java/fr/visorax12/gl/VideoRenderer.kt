package fr.visorax12.gl

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.util.Log
import android.view.Surface
import fr.visorax12.ImageSettings
import fr.visorax12.video.Defish
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * L'image du décodeur passe par la puce graphique avant l'écran.
 *
 * Le décodeur écrit dans une texture ; on la redessine à l'écran avec, selon
 * les réglages, ces traitements :
 * - defish : pour chaque pixel affiché, on lit le pixel source que donne le
 *   modèle d'objectif (voir Defish) ;
 * - saturation puis contraste, autour de la luminosité ;
 * - mid detail : écart entre l'image et son flou, remis sur les tons moyens.
 *   Le flou est calculé sur une image réduite de moitié, en
 *   deux passes, pour ménager la puce ;
 * - denoise : mélange temporel. Chaque image est
 *   mélangée à l'accumulation des précédentes : un quart de neuf à l'arrêt,
 *   tout en neuf là où ça bouge. Fait en premier, sur l'image d'origine ; le
 *   reste travaille alors sur l'image débruitée.
 *
 * Tout réglage neutre : l'image est recopiée telle quelle.
 * Tant qu'aucune image n'est arrivée, l'écran est noir.
 */
class VideoRenderer(
    private val view: GLSurfaceView,
    private val settings: ImageSettings,
    /** La surface où le décodeur doit écrire ; rappelé si elle est recréée. */
    private val onSurface: (Surface) -> Unit,
) : GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {

    private var texture = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null
    private val matrix = FloatArray(16)

    @Volatile
    private var pending = false

    @Volatile
    private var hasFrame = false

    @Volatile
    private var videoWidth = 1920

    @Volatile
    private var videoHeight = 1080
    private var screenWidth = 1
    private var screenHeight = 1

    // Deux variantes selon la source : [0] l'image du décodeur, [1] l'image débruitée.
    private val final = IntArray(2)
    private val blurH = IntArray(2)
    private var blurV = 0
    private var temporal = 0
    private val acc = IntArray(2)
    private val accTex = IntArray(2)
    private var accWidth = 0
    private var accHeight = 0
    private var accIndex = 0
    private var accValid = false
    private var accBroken = false
    private val identity = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
    private val fbo = IntArray(2)
    private val fboTex = IntArray(2)
    private var blurWidth = 0
    private var blurHeight = 0

    /** Images dessinées à l'écran depuis le début (pour les mesures). */
    @Volatile
    var drawn = 0L
        private set

    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).position(0) }

    /** Nouvelle session : écran noir jusqu'à la prochaine image. */
    fun blank() {
        hasFrame = false
        accValid = false
        view.requestRender()
    }

    fun setVideoSize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            videoWidth = width
            videoHeight = height
        }
    }

    override fun onFrameAvailable(st: SurfaceTexture) {
        pending = true
        view.requestRender()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        for (i in 0 until 2) {
            final[i] = program(VERTEX, source(i == 0, FINAL))
            blurH[i] = program(VERTEX, source(i == 0, BLUR_H))
        }
        blurV = program(VERTEX, BLUR_V)
        temporal = program(VERTEX, source(true, TEMPORAL))
        blurWidth = 0
        accWidth = 0
        accValid = false
        accBroken = false
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        texture = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        params(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        surface?.release()
        surfaceTexture?.release()
        val st = SurfaceTexture(texture)
        st.setOnFrameAvailableListener(this)
        surfaceTexture = st
        hasFrame = false
        pending = false
        val s = Surface(st)
        surface = s
        onSurface(s)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        screenWidth = width
        screenHeight = height
    }

    override fun onDrawFrame(gl: GL10?) {
        val st = surfaceTexture ?: return
        var fresh = false
        if (pending) {
            pending = false
            try {
                st.updateTexImage()
                st.getTransformMatrix(matrix)
                hasFrame = true
                fresh = true
            } catch (e: RuntimeException) {
                Log.w(TAG, "image non prise", e)
            }
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, screenWidth, screenHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        if (!hasFrame) return

        val w = videoWidth
        val h = videoHeight
        val saturation = settings.saturation
        val contrast = settings.contrast
        val amount = settings.midDetail / 50f // 50 → 1
        val strength = settings.defish.toDouble()

        // Denoise : une fois par image neuve, jamais sur un simple redessin.
        var denoised = false
        if (settings.denoise && !accBroken) {
            ensureAccumulators(w, h)
            if (!accBroken && (fresh || !accValid)) {
                val next = 1 - accIndex
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, acc[next])
                GLES20.glViewport(0, 0, accWidth, accHeight)
                GLES20.glUseProgram(temporal)
                bindVideo(temporal)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, accTex[accIndex])
                GLES20.glUniform1i(uniform(temporal, "uAcc"), 1)
                GLES20.glUniform1f(uniform(temporal, "uSeed"), if (accValid) 0f else 1f)
                GLES20.glUniform2f(uniform(temporal, "uPixel"), 1f / accWidth, 1f / accHeight)
                draw(temporal)
                accIndex = next
                accValid = true
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            }
            denoised = accValid
        } else {
            accValid = false
        }
        val v = if (denoised) 1 else 0
        val final = final[v]
        val blurH = blurH[v]
        fun bindSource(program: Int) {
            if (!denoised) {
                bindVideo(program)
                return
            }
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, accTex[accIndex])
            GLES20.glUniform1i(uniform(program, "uVideo"), 0)
            GLES20.glUniformMatrix4fv(uniform(program, "uMatrix"), 1, false, identity, 0)
        }

        if (amount > 0.004f) {
            ensureBlurTargets(w / 2, h / 2)
            // Passe 1 : image réduite de moitié, luminosité après contraste, flou horizontal.
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0])
            GLES20.glViewport(0, 0, blurWidth, blurHeight)
            GLES20.glUseProgram(blurH)
            bindSource(blurH)
            GLES20.glUniform1f(uniform(blurH, "uContrast"), contrast)
            GLES20.glUniform2f(uniform(blurH, "uStep"), TAP / blurWidth, 0f)
            draw(blurH)
            // Passe 2 : flou vertical.
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[1])
            GLES20.glUseProgram(blurV)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex[0])
            GLES20.glUniform1i(uniform(blurV, "uBlur"), 1)
            GLES20.glUniform2f(uniform(blurV, "uStep"), 0f, TAP / blurHeight)
            draw(blurV)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        }

        // Passe finale, à l'écran, en gardant les proportions de la vidéo.
        var vw = screenWidth
        var vh = screenWidth * h / w
        if (vh > screenHeight) {
            vh = screenHeight
            vw = screenHeight * w / h
        }
        GLES20.glViewport((screenWidth - vw) / 2, (screenHeight - vh) / 2, vw, vh)
        GLES20.glUseProgram(final)
        bindSource(final)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (amount > 0.004f) fboTex[1] else 0)
        GLES20.glUniform1i(uniform(final, "uBlur"), 1)
        GLES20.glUniform1f(uniform(final, "uSaturation"), saturation)
        GLES20.glUniform1f(uniform(final, "uContrast"), contrast)
        GLES20.glUniform1f(uniform(final, "uAmount"), if (amount > 0.004f) amount else 0f)
        if (strength >= 0.01) {
            val lens = Defish.lens(strength, w, h)
            GLES20.glUniform1f(uniform(final, "uDefish"), 1f)
            GLES20.glUniform2f(uniform(final, "uSize"), lens.w.toFloat(), lens.h.toFloat())
            GLES20.glUniform4f(uniform(final, "uCrop"), lens.x0.toFloat(), lens.y0.toFloat(), lens.cw.toFloat(), lens.ch.toFloat())
            GLES20.glUniform2f(uniform(final, "uCenter"), lens.cx.toFloat(), lens.cy.toFloat())
            GLES20.glUniform2f(uniform(final, "uFocal"), lens.baseF.toFloat(), lens.loupeF.toFloat())
            GLES20.glUniform3f(uniform(final, "uK"), lens.k0.toFloat(), lens.k1.toFloat(), lens.k2.toFloat())
        } else {
            GLES20.glUniform1f(uniform(final, "uDefish"), 0f)
        }
        draw(final)
        drawn++
    }

    private fun bindVideo(program: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glUniform1i(uniform(program, "uVideo"), 0)
        GLES20.glUniformMatrix4fv(uniform(program, "uMatrix"), 1, false, matrix, 0)
    }

    private fun draw(program: Int) {
        val position = GLES20.glGetAttribLocation(program, "aPosition")
        GLES20.glEnableVertexAttribArray(position)
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun uniform(program: Int, name: String) = GLES20.glGetUniformLocation(program, name)

    private fun params(target: Int) {
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun ensureBlurTargets(width: Int, height: Int) {
        if (width == blurWidth && height == blurHeight) return
        if (blurWidth != 0) {
            GLES20.glDeleteFramebuffers(2, fbo, 0)
            GLES20.glDeleteTextures(2, fboTex, 0)
        }
        GLES20.glGenFramebuffers(2, fbo, 0)
        GLES20.glGenTextures(2, fboTex, 0)
        for (i in 0 until 2) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex[i])
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
            )
            params(GLES20.GL_TEXTURE_2D)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[i])
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTex[i], 0,
            )
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        blurWidth = width
        blurHeight = height
    }

    /** L'accumulation du denoise, à la taille de la vidéo, sur 10 bits pour ne pas laisser de traînée. */
    private fun ensureAccumulators(width: Int, height: Int) {
        if (width == accWidth && height == accHeight) return
        if (accWidth != 0) {
            GLES20.glDeleteFramebuffers(2, acc, 0)
            GLES20.glDeleteTextures(2, accTex, 0)
        }
        GLES20.glGenFramebuffers(2, acc, 0)
        GLES20.glGenTextures(2, accTex, 0)
        for (i in 0 until 2) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, accTex[i])
            GLES30.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGB10_A2, width, height, 0,
                GLES20.GL_RGBA, GLES30.GL_UNSIGNED_INT_2_10_10_10_REV, null,
            )
            params(GLES20.GL_TEXTURE_2D)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, acc[i])
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, accTex[i], 0,
            )
            val state = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            if (state != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                Log.e(TAG, "denoise impossible sur cette puce (code $state)")
                accBroken = true
            }
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        accWidth = width
        accHeight = height
        accIndex = 0
        accValid = false
    }

    /** Le même programme pour les deux sources : l'image du décodeur ou une texture ordinaire. */
    private fun source(decoder: Boolean, body: String): String =
        (if (decoder) "#extension GL_OES_EGL_image_external : require\n" else "") +
            "precision highp float;\nuniform " + (if (decoder) "samplerExternalOES" else "sampler2D") + " uVideo;\n" + body

    private fun program(vertex: String, fragment: String): Int {
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vertex))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fragment))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) Log.e(TAG, "programme graphique refusé : " + GLES20.glGetProgramInfoLog(p))
        return p
    }

    private fun shader(type: Int, source: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, source)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) Log.e(TAG, "shader refusé : " + GLES20.glGetShaderInfoLog(s))
        return s
    }

    companion object {
        const val TAG = "VisorAX12"

        // Flou gaussien d'écart 1,8 pixel sur l'image entière,
        // soit 0,9 sur l'image réduite de moitié. Cinq points ramenés à trois
        // lectures grâce au filtrage de la puce : centre 0,445, côtés 0,2776 à 1,135 pixel.
        const val TAP = 1.135f
        private const val W_CENTER = "0.4448"
        private const val W_SIDE = "0.2776"

        private const val VERTEX = """
attribute vec2 aPosition;
varying vec2 vUv;
void main() {
    vUv = aPosition * 0.5 + 0.5;
    gl_Position = vec4(aPosition, 0.0, 1.0);
}
"""

        // Luminosité telle qu'elle sera après saturation et contraste : la saturation
        // ne la change pas, le contraste la déplace autour du gris 0,5.
        private const val LUMA = """
const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);
float graded(vec3 c, float contrast) {
    float y = dot(c, LUMA);
    if (abs(contrast - 1.0) > 0.004 && y > 0.00001) y = clamp((y - 0.5) * contrast + 0.5, 0.0, 1.0);
    return y;
}
"""

        // 0,75 gardé à l'arrêt, seuils de mouvement 4 et 16 sur 255.
        // L'écart de luminosité est pris sur quatre lectures à cheval sur les pixels voisins,
        // pour qu'un pixel bruité seul ne compte pas pour un mouvement.
        private const val TEMPORAL = """
uniform sampler2D uAcc;
uniform mat4 uMatrix;
uniform vec2 uPixel;
uniform float uSeed;
varying vec2 vUv;
const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);
vec3 cur(vec2 uv) {
    return texture2D(uVideo, (uMatrix * vec4(uv, 0.0, 1.0)).xy).rgb;
}
float gap(vec2 uv) {
    return abs(dot(cur(uv) - texture2D(uAcc, uv).rgb, LUMA));
}
void main() {
    vec3 c = cur(vUv);
    if (uSeed > 0.5) {
        gl_FragColor = vec4(c, 1.0);
        return;
    }
    vec3 a = texture2D(uAcc, vUv).rgb;
    vec2 o = uPixel * 0.5;
    float sum = gap(vUv + o) + gap(vUv - o) + gap(vUv + vec2(o.x, -o.y)) + gap(vUv + vec2(-o.x, o.y));
    float moved = clamp((sum * 0.25 - 4.0 / 255.0) * (255.0 / 12.0), 0.0, 1.0);
    float k = 0.25 + 0.75 * moved;
    gl_FragColor = vec4(a + k * (c - a), 1.0);
}
"""

        private const val BLUR_H = """
uniform mat4 uMatrix;
uniform float uContrast;
uniform vec2 uStep;
varying vec2 vUv;
$LUMA
float at(vec2 uv) {
    return graded(texture2D(uVideo, (uMatrix * vec4(uv, 0.0, 1.0)).xy).rgb, uContrast);
}
void main() {
    float y = at(vUv) * $W_CENTER + (at(vUv - uStep) + at(vUv + uStep)) * $W_SIDE;
    gl_FragColor = vec4(y, y, y, 1.0);
}
"""

        private const val BLUR_V = """
precision highp float;
uniform sampler2D uBlur;
uniform vec2 uStep;
varying vec2 vUv;
void main() {
    float y = texture2D(uBlur, vUv).r * $W_CENTER +
        (texture2D(uBlur, vUv - uStep).r + texture2D(uBlur, vUv + uStep).r) * $W_SIDE;
    gl_FragColor = vec4(y, y, y, 1.0);
}
"""

        private const val FINAL = """
uniform sampler2D uBlur;
uniform mat4 uMatrix;
uniform float uSaturation;
uniform float uContrast;
uniform float uAmount;
uniform float uDefish;
uniform vec2 uSize;
uniform vec4 uCrop;
uniform vec2 uCenter;
uniform vec2 uFocal;
uniform vec3 uK;
varying vec2 vUv;
$LUMA
void main() {
    vec2 src = vUv;
    if (uDefish > 0.5) {
        // Pixel affiché → pixel source, en pixels de l'image d'origine (Defish.Lens.map).
        vec2 p = uCrop.xy + vUv * uCrop.zw - 0.5;
        vec2 n = (p - uCenter) / uFocal.y;
        float r2 = dot(n, n);
        float radial = 1.0 + uK.x * r2 + uK.y * r2 * r2 + uK.z * r2 * r2 * r2;
        src = (uCenter + uFocal.x * n * radial + 0.5) / uSize;
        if (src.x < 0.0 || src.x > 1.0 || src.y < 0.0 || src.y > 1.0) {
            gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
            return;
        }
    }
    vec3 c = texture2D(uVideo, (uMatrix * vec4(src, 0.0, 1.0)).xy).rgb;
    float y = dot(c, LUMA);
    c = y + (c - y) * uSaturation;
    y = dot(c, LUMA);
    if (abs(uContrast - 1.0) > 0.004 && y > 0.00001) {
        float yc = clamp((y - 0.5) * uContrast + 0.5, 0.0, 1.0);
        c *= yc / y;
        y = yc;
    }
    if (uAmount > 0.0) {
        float d = y - texture2D(uBlur, src).r;
        float ad = abs(d);
        d = ad < 0.008 ? 0.0 : sign(d) * (ad - 0.008);
        c += d * uAmount * clamp(y * (1.0 - y) * 4.0, 0.0, 1.0);
    }
    gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
}
"""
    }
}
