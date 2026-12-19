package com.cardboardsbs;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.opengl.Matrix;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Загружает и рисует компактные 3D-модели контроллеров (Nintendo Switch Joy-Con и Samsung Gear VR Controller)
 * в OpenGL ES 2.0 за 1 draw call с Blinn-Phong освещением, бликами и мягкой подсветкой при нажатии.
 * Формат C3M1: magic[4] + vertCount(u32 LE) + idxCount(u32 LE) + float32[vertCount*8] (px,py,pz,nx,ny,nz,u,v) + uint16[idxCount].
 */
final class ControllerMesh {

    private static final String VS =
            "attribute vec3 aPos;\n" +
            "attribute vec3 aNorm;\n" +
            "attribute vec2 aUV;\n" +
            "uniform mat4 uMVP;\n" +
            "uniform mat4 uModel;\n" +
            "varying vec3 vWorldPos;\n" +
            "varying vec3 vWorldNorm;\n" +
            "varying vec2 vUV;\n" +
            "void main(){\n" +
            "  vec4 wp = uModel * vec4(aPos, 1.0);\n" +
            "  vWorldPos = wp.xyz;\n" +
            "  vWorldNorm = normalize(mat3(uModel) * aNorm);\n" +
            "  vUV = aUV;\n" +
            "  gl_Position = uMVP * vec4(aPos, 1.0);\n" +
            "}\n";

    private static final String FS =
            "precision mediump float;\n" +
            "varying vec3 vWorldPos;\n" +
            "varying vec3 vWorldNorm;\n" +
            "varying vec2 vUV;\n" +
            "uniform sampler2D uTex;\n" +
            "uniform vec3 uEyePos;\n" +
            "uniform vec3 uGlowColor;\n" +
            "uniform float uGlowAmount;\n" +
            "void main(){\n" +
            "  vec3 base = texture2D(uTex, vUV).rgb;\n" +
            "  vec3 n = normalize(vWorldNorm);\n" +
            "  vec3 v = normalize(uEyePos - vWorldPos);\n" +
            "  vec3 l = normalize(vec3(0.45, 0.80, 0.55));\n" +
            "  vec3 l2 = normalize(vec3(-0.60, 0.20, -0.50));\n" +
            "  float diff1 = max(dot(n, l), 0.0);\n" +
            "  float diff2 = max(dot(n, l2), 0.0);\n" +
            "  float hemi = n.y * 0.5 + 0.5;\n" +
            "  vec3 amb = mix(vec3(0.24, 0.25, 0.28), vec3(0.48, 0.50, 0.54), hemi);\n" +
            "  vec3 h = normalize(l + v);\n" +
            "  float spec = pow(max(dot(n, h), 0.0), 28.0) * 0.45;\n" +
            "  float rim = pow(1.0 - max(dot(n, v), 0.0), 3.0);\n" +
            "  vec3 col = base * (amb + vec3(0.85) * diff1 + vec3(0.28, 0.30, 0.36) * diff2) + vec3(spec);\n" +
            "  col += uGlowColor * rim * (0.20 + uGlowAmount * 0.85);\n" +
            "  gl_FragColor = vec4(col, 1.0);\n" +
            "}\n";

    private static int prog = 0;
    private static int aPos, aNorm, aUV, uMVP, uModel, uTex, uEyePos, uGlowColor, uGlowAmount;

    private int vbo = 0, ibo = 0, texId = 0;
    private int idxCount = 0;
    private boolean ready = false;
    private final float[] mvp = new float[16];

    private ControllerMesh() { }

    static void initProgram() {
        int v = compile(GLES20.GL_VERTEX_SHADER, VS);
        int f = compile(GLES20.GL_FRAGMENT_SHADER, FS);
        prog = GLES20.glCreateProgram();
        GLES20.glAttachShader(prog, v);
        GLES20.glAttachShader(prog, f);
        GLES20.glLinkProgram(prog);
        aPos = GLES20.glGetAttribLocation(prog, "aPos");
        aNorm = GLES20.glGetAttribLocation(prog, "aNorm");
        aUV = GLES20.glGetAttribLocation(prog, "aUV");
        uMVP = GLES20.glGetUniformLocation(prog, "uMVP");
        uModel = GLES20.glGetUniformLocation(prog, "uModel");
        uTex = GLES20.glGetUniformLocation(prog, "uTex");
        uEyePos = GLES20.glGetUniformLocation(prog, "uEyePos");
        uGlowColor = GLES20.glGetUniformLocation(prog, "uGlowColor");
        uGlowAmount = GLES20.glGetUniformLocation(prog, "uGlowAmount");
    }

    static ControllerMesh load(Context ctx, String meshAsset, String texAsset) {
        ControllerMesh m = new ControllerMesh();
        try {
            byte[] raw = readAll(ctx.getAssets().open(meshAsset));
            if (raw == null || raw.length < 16) return m;
            if (raw[0] != 'C' || raw[1] != '3' || raw[2] != 'M' || raw[3] != '1') return m;

            ByteBuffer hdr = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            int vertCount = hdr.getInt(4);
            int idxCount = hdr.getInt(8);
            int vertBytes = vertCount * 8 * 4;
            int idxBytes = idxCount * 2;
            if (12 + vertBytes + idxBytes > raw.length || vertCount <= 0 || idxCount <= 0) return m;

            ByteBuffer vBuf = ByteBuffer.allocateDirect(vertBytes).order(ByteOrder.nativeOrder());
            vBuf.put(raw, 12, vertBytes).position(0);

            ByteBuffer iBuf = ByteBuffer.allocateDirect(idxBytes).order(ByteOrder.nativeOrder());
            iBuf.put(raw, 12 + vertBytes, idxBytes).position(0);

            int[] bufs = new int[2];
            GLES20.glGenBuffers(2, bufs, 0);
            m.vbo = bufs[0];
            m.ibo = bufs[1];

            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, m.vbo);
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, vertBytes, vBuf, GLES20.GL_STATIC_DRAW);
            GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, m.ibo);
            GLES20.glBufferData(GLES20.GL_ELEMENT_ARRAY_BUFFER, idxBytes, iBuf, GLES20.GL_STATIC_DRAW);
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
            GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0);

            m.idxCount = idxCount;

            int[] tex = new int[1];
            GLES20.glGenTextures(1, tex, 0);
            m.texId = tex[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, m.texId);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

            Bitmap bmp;
            try (InputStream in = ctx.getAssets().open(texAsset)) {
                bmp = BitmapFactory.decodeStream(in);
            }
            if (bmp != null) {
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
                GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D);
                bmp.recycle();
                m.ready = true;
            }
        } catch (Throwable ignored) {
            m.ready = false;
        }
        return m;
    }

    boolean isReady() { return ready; }

    void draw(float[] vpMat, float[] modelMat, float[] eyePos,
              float gr, float gg, float gb, float glowAmount) {
        if (!ready || prog == 0 || idxCount <= 0) return;

        Matrix.multiplyMM(mvp, 0, vpMat, 0, modelMat, 0);
        GLES20.glUseProgram(prog);
        GLES20.glUniformMatrix4fv(uMVP, 1, false, mvp, 0);
        GLES20.glUniformMatrix4fv(uModel, 1, false, modelMat, 0);
        GLES20.glUniform3f(uEyePos, eyePos[0], eyePos[1], eyePos[2]);
        GLES20.glUniform3f(uGlowColor, gr, gg, gb);
        GLES20.glUniform1f(uGlowAmount, glowAmount);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
        GLES20.glUniform1i(uTex, 0);

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo);
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, ibo);

        int stride = 8 * 4;
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, stride, 0);
        GLES20.glEnableVertexAttribArray(aNorm);
        GLES20.glVertexAttribPointer(aNorm, 3, GLES20.GL_FLOAT, false, stride, 3 * 4);
        GLES20.glEnableVertexAttribArray(aUV);
        GLES20.glVertexAttribPointer(aUV, 2, GLES20.GL_FLOAT, false, stride, 6 * 4);

        GLES20.glDisable(GLES20.GL_CULL_FACE);
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, idxCount, GLES20.GL_UNSIGNED_SHORT, 0);

        GLES20.glDisableVertexAttribArray(aUV);
        GLES20.glDisableVertexAttribArray(aNorm);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0);
    }

    void release() {
        if (vbo != 0) { GLES20.glDeleteBuffers(1, new int[]{vbo}, 0); vbo = 0; }
        if (ibo != 0) { GLES20.glDeleteBuffers(1, new int[]{ibo}, 0); ibo = 0; }
        if (texId != 0) { GLES20.glDeleteTextures(1, new int[]{texId}, 0); texId = 0; }
        ready = false;
    }

    private static byte[] readAll(InputStream in) {
        try (InputStream is = in) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int compile(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        return s;
    }
}
