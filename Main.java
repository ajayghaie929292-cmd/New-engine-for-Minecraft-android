package com.mega.engine;

import android.app.Activity;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import java.nio.*;
import java.util.*;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;
import static android.opengl.GLES20.*;

public class Main extends Activity implements GLSurfaceView.Renderer, View.OnTouchListener {
    static final int W = 16, H = 48, MAX_QUADS = 16000;
    static final float[] SCALES = {1f, .75f, .5f, .35f};
    static final int[] DISTANCES = {4, 6, 8, 12};
    static final int[][] COLORS = {{0, 0, 0}, {90, 170, 60}, {134, 96, 62}, {125, 125, 132}, {218, 202, 140}};

    static class Chunk { int x, z, vbo, quads; }

    final HashMap<Long, Chunk> chunks = new HashMap<>();
    final ByteBuffer verts = ByteBuffer.allocateDirect(MAX_QUADS * 32);
    final float[] proj = new float[16], view = new float[16], vp = new float[16];
    final int[] hm = new int[(W + 2) * (W + 2)];
    int program, ibo, aPos, aColor, uVp, uOrigin, uFog;
    float camX = 8, camY = 40, camZ = 8, aspect = 1;
    volatile float yaw, pitch = 20, joyX, joyY;
    volatile int scale = 2, dist = 1;
    int moveId = -1, lookId = -1;
    float startX, startY, lastX, lastY;
    long lastFrame, lastHud;
    int frames;
    GLSurfaceView gl;
    TextView hud;

    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        gl = new GLSurfaceView(this);
        gl.setEGLContextClientVersion(2);
        gl.setRenderer(this);
        gl.setOnTouchListener(this);
        hud = new TextView(this);
        hud.setTextColor(0xff000000);
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.addView(hud);
        bar.addView(button("Resolution", () -> { scale = (scale + 1) % SCALES.length; resize(); }));
        bar.addView(button("Distance", () -> dist = (dist + 1) % DISTANCES.length));
        FrameLayout root = new FrameLayout(this);
        root.addView(gl);
        root.addView(bar, new FrameLayout.LayoutParams(-2, -2));
        setContentView(root);
        gl.post(this::resize);
    }

    Button button(String text, Runnable action) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(v -> action.run());
        return b;
    }

    // Render fewer pixels and let the phone's hardware upscale the image.
    void resize() {
        if (gl.getWidth() > 0)
            gl.getHolder().setFixedSize((int) (gl.getWidth() * SCALES[scale]), (int) (gl.getHeight() * SCALES[scale]));
    }

    @Override protected void onPause() { super.onPause(); gl.onPause(); }
    @Override protected void onResume() { super.onResume(); gl.onResume(); }

    static float clamp(float v, float m) { return Math.max(-m, Math.min(m, v)); }

    // Left half of the screen moves, right half looks around.
    @Override public boolean onTouch(View v, MotionEvent e) {
        int a = e.getActionMasked(), i = e.getActionIndex(), id = e.getPointerId(i);
        if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_POINTER_DOWN) {
            if (e.getX(i) < v.getWidth() / 2f && moveId < 0) {
                moveId = id; startX = e.getX(i); startY = e.getY(i);
            } else if (lookId < 0) {
                lookId = id; lastX = e.getX(i); lastY = e.getY(i);
            }
        } else if (a == MotionEvent.ACTION_MOVE) {
            for (int k = 0; k < e.getPointerCount(); k++) {
                int p = e.getPointerId(k);
                if (p == moveId) {
                    joyX = clamp((e.getX(k) - startX) / 120f, 1);
                    joyY = clamp((e.getY(k) - startY) / 120f, 1);
                }
                if (p == lookId) {
                    yaw += (e.getX(k) - lastX) * .25f;
                    pitch = clamp(pitch + (e.getY(k) - lastY) * .25f, 89);
                    lastX = e.getX(k); lastY = e.getY(k);
                }
            }
        } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_POINTER_UP || a == MotionEvent.ACTION_CANCEL) {
            if (id == moveId || a == MotionEvent.ACTION_CANCEL) { moveId = -1; joyX = joyY = 0; }
            if (id == lookId || a == MotionEvent.ACTION_CANCEL) lookId = -1;
        }
        return true;
    }

    static int shader(int type, String src) {
        int s = glCreateShader(type);
        glShaderSource(s, src);
        glCompileShader(s);
        int[] ok = new int[1];
        glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException(glGetShaderInfoLog(s));
        return s;
    }

    @Override public void onSurfaceCreated(GL10 g, EGLConfig config) {
        chunks.clear();
        program = glCreateProgram();
        glAttachShader(program, shader(GL_VERTEX_SHADER,
            "attribute vec4 p; attribute vec4 c; uniform mat4 vp; uniform vec3 origin; uniform float fogEnd;" +
            "varying lowp vec3 v; void main() { gl_Position = vp * vec4(p.xyz + origin, 1.0);" +
            "v = mix(c.rgb, vec3(0.6, 0.8, 1.0), clamp(gl_Position.w / fogEnd * 2.0 - 1.0, 0.0, 1.0)); }"));
        glAttachShader(program, shader(GL_FRAGMENT_SHADER,
            "precision mediump float; varying lowp vec3 v; void main() { gl_FragColor = vec4(v, 1.0); }"));
        glLinkProgram(program);
        aPos = glGetAttribLocation(program, "p");
        aColor = glGetAttribLocation(program, "c");
        uVp = glGetUniformLocation(program, "vp");
        uOrigin = glGetUniformLocation(program, "origin");
        uFog = glGetUniformLocation(program, "fogEnd");

        // One index buffer shared by every chunk.
        ShortBuffer idx = ByteBuffer.allocateDirect(MAX_QUADS * 12).order(ByteOrder.nativeOrder()).asShortBuffer();
        for (int q = 0; q < MAX_QUADS; q++)
            for (int k : new int[]{0, 1, 2, 0, 2, 3}) idx.put((short) (q * 4 + k));
        idx.flip();
        int[] id = new int[1];
        glGenBuffers(1, id, 0);
        ibo = id[0];
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ibo);
        glBufferData(GL_ELEMENT_ARRAY_BUFFER, MAX_QUADS * 12, idx, GL_STATIC_DRAW);

        glEnable(GL_DEPTH_TEST);
        glEnable(GL_CULL_FACE);
        glClearColor(.6f, .8f, 1f, 1f);
    }

    @Override public void onSurfaceChanged(GL10 g, int w, int h) {
        glViewport(0, 0, w, h);
        aspect = (float) w / h;
    }

    @Override public void onDrawFrame(GL10 g) {
        long now = System.nanoTime();
        float dt = Math.min((now - lastFrame) / 1e9f, .1f);
        lastFrame = now;
        double ry = Math.toRadians(yaw), rp = Math.toRadians(pitch);
        float speed = 24 * dt, f = -joyY * speed, s = joyX * speed;
        camX += (float) (Math.sin(ry) * Math.cos(rp) * f + Math.cos(ry) * s);
        camZ += (float) (-Math.cos(ry) * Math.cos(rp) * f + Math.sin(ry) * s);
        camY -= (float) (Math.sin(rp) * f);

        int radius = DISTANCES[dist];
        float fog = radius * 16;
        Matrix.perspectiveM(proj, 0, 70, aspect, .5f, fog + 32);
        Matrix.setIdentityM(view, 0);
        Matrix.rotateM(view, 0, pitch, 1, 0, 0);
        Matrix.rotateM(view, 0, yaw, 0, 1, 0);
        Matrix.multiplyMM(vp, 0, proj, 0, view, 0);

        glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
        glUseProgram(program);
        glUniformMatrix4fv(uVp, 1, false, vp, 0);
        glUniform1f(uFog, fog);
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ibo);
        glEnableVertexAttribArray(aPos);
        glEnableVertexAttribArray(aColor);

        int cx = (int) Math.floor(camX / W), cz = (int) Math.floor(camZ / W);
        int budget = 1, drawn = 0, tris = 0;
        // Nearest rings first: close chunks load first and hide the far ones early.
        for (int ring = 0; ring <= radius; ring++)
            for (int dx = -ring; dx <= ring; dx++)
                for (int dz = -ring; dz <= ring; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != ring) continue;
                    int x = cx + dx, z = cz + dz;
                    long key = ((long) x << 32) | (z & 0xffffffffL);
                    Chunk c = chunks.get(key);
                    if (c == null) {
                        if (budget-- <= 0) continue;
                        chunks.put(key, c = build(x, z));
                    }
                    float ox = x * W - camX, oz = z * W - camZ;
                    if (c.quads == 0 || !visible(ox, -camY, oz)) continue;
                    glBindBuffer(GL_ARRAY_BUFFER, c.vbo);
                    glVertexAttribPointer(aPos, 4, GL_UNSIGNED_BYTE, false, 8, 0);
                    glVertexAttribPointer(aColor, 4, GL_UNSIGNED_BYTE, true, 8, 4);
                    glUniform3f(uOrigin, ox, -camY, oz);
                    glDrawElements(GL_TRIANGLES, c.quads * 6, GL_UNSIGNED_SHORT, 0);
                    drawn++;
                    tris += c.quads * 2;
                }

        frames++;
        if (now - lastHud >= 1_000_000_000L) {
            String text = "FPS " + Math.round(frames * 1e9 / (now - lastHud)) + "  chunks " + drawn + "  triangles " + tris
                + "\nresolution " + (int) (SCALES[scale] * 100) + "%  distance " + radius;
            runOnUiThread(() -> hud.setText(text));
            for (Iterator<Chunk> it = chunks.values().iterator(); it.hasNext(); ) {
                Chunk c = it.next();
                if (Math.abs(c.x - cx) > radius + 2 || Math.abs(c.z - cz) > radius + 2) {
                    glDeleteBuffers(1, new int[]{c.vbo}, 0);
                    it.remove();
                }
            }
            frames = 0;
            lastHud = now;
        }
    }

    // Frustum culling: skip chunks the camera cannot see.
    boolean visible(float x, float y, float z) {
        for (int i = 0; i < 6; i++) {
            int r = i / 2;
            float s = (i & 1) == 0 ? 1 : -1;
            float a = vp[3] + s * vp[r], b = vp[7] + s * vp[4 + r], c = vp[11] + s * vp[8 + r], d = vp[15] + s * vp[12 + r];
            if (a * (a > 0 ? x + W : x) + b * (b > 0 ? y + H : y) + c * (c > 0 ? z + W : z) + d < 0) return false;
        }
        return true;
    }

    static int height(int x, int z) {
        return (int) (18 + 9 * Math.sin(x * .045) * Math.cos(z * .038)
            + 4 * Math.sin((x + z) * .11) + 3 * Math.cos((x - 2 * z) * .027));
    }

    // 0 air, 1 grass, 2 dirt, 3 stone, 4 sand
    int block(int x, int y, int z) {
        if (y < 0) return 3;
        int h = hm[x + 1 + (z + 1) * (W + 2)];
        if (y > h) return 0;
        return y == h ? (h < 14 ? 4 : 1) : y > h - 4 ? 2 : 3;
    }

    // Greedy meshing: merge neighbouring faces of the same block into big rectangles.
    Chunk build(int cx, int cz) {
        for (int z = -1; z <= W; z++)
            for (int x = -1; x <= W; x++)
                hm[x + 1 + (z + 1) * (W + 2)] = height(cx * W + x, cz * W + z);
        verts.clear();
        int quads = 0;
        int[] size = {W, H, W};
        for (int d = 0; d < 3; d++) {
            int u = (d + 1) % 3, v = (d + 2) % 3, su = size[u], sv = size[v];
            int[] p = new int[3], mask = new int[su * sv];
            for (p[d] = -1; p[d] < size[d]; ) {
                int n = 0;
                for (p[v] = 0; p[v] < sv; p[v]++)
                    for (p[u] = 0; p[u] < su; p[u]++) {
                        int a = block(p[0], p[1], p[2]);
                        int b = block(p[0] + (d == 0 ? 1 : 0), p[1] + (d == 1 ? 1 : 0), p[2] + (d == 2 ? 1 : 0));
                        mask[n++] = a != 0 && b == 0 && p[d] >= 0 ? a
                            : a == 0 && b != 0 && p[d] < size[d] - 1 ? -b : 0;
                    }
                p[d]++;
                for (int j = 0; j < sv; j++)
                    for (int i = 0; i < su; i++) {
                        int m = mask[i + j * su];
                        if (m == 0) continue;
                        int w = 1, h = 1;
                        while (i + w < su && mask[i + w + j * su] == m) w++;
                        grow:
                        for (; j + h < sv; h++)
                            for (int k = 0; k < w; k++)
                                if (mask[i + k + (j + h) * su] != m) break grow;
                        for (int l = 0; l < h; l++)
                            Arrays.fill(mask, i + (j + l) * su, i + w + (j + l) * su, 0);
                        if (quads < MAX_QUADS) {
                            quad(p, d, u, v, i, j, w, h, m);
                            quads++;
                        }
                    }
            }
        }
        Chunk c = new Chunk();
        c.x = cx;
        c.z = cz;
        c.quads = quads;
        int[] id = new int[1];
        glGenBuffers(1, id, 0);
        c.vbo = id[0];
        verts.flip();
        glBindBuffer(GL_ARRAY_BUFFER, c.vbo);
        glBufferData(GL_ARRAY_BUFFER, verts.limit(), verts, GL_STATIC_DRAW);
        return c;
    }

    // Each corner is only 8 bytes: position and color.
    void quad(int[] p, int d, int u, int v, int i, int j, int w, int h, int m) {
        int[] rgb = COLORS[Math.abs(m)];
        float shade = d == 1 ? (m > 0 ? 1f : .5f) : d == 0 ? .7f : .84f;
        for (int k = 0; k < 4; k++) {
            int corner = m > 0 ? k : (4 - k) % 4;
            int[] q = p.clone();
            q[u] = i + (corner == 1 || corner == 2 ? w : 0);
            q[v] = j + (corner >= 2 ? h : 0);
            float light = shade * (.75f + q[1] * .008f);
            verts.put((byte) q[0]).put((byte) q[1]).put((byte) q[2]).put((byte) 0);
            verts.put((byte) (rgb[0] * light)).put((byte) (rgb[1] * light)).put((byte) (rgb[2] * light)).put((byte) 255);
        }
    }
}
