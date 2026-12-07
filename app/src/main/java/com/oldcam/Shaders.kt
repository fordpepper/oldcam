package com.oldcam

/**
 * All image processing is these hand-written GLSL formulas: blur, colour matrix, noise, grain,
 * vignette, etc. No machine learning, no "enhancement" models.
 */
object Shaders {

    const val VERTEX = """
attribute vec2 aPos;
varying vec2 vUv;
void main() {
    vUv = aPos * 0.5 + 0.5;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

    /** Draws an already-processed frame (FBO texture) with a rotation/flip matrix. */
    const val DISPLAY_FRAG = """
precision mediump float;
varying vec2 vUv;
uniform sampler2D sTex;
uniform mat4 uM;
void main() {
    gl_FragColor = texture2D(sTex, (uM * vec4(vUv, 0.0, 1.0)).xy);
}
"""

    /** Plain camera image (with the extra gain) into a tiny buffer, for the exposure meter. */
    const val METER_FRAG = """#extension GL_OES_EGL_image_external : require
precision mediump float;
varying vec2 vUv;
uniform samplerExternalOES sTex;
uniform mat4 uXf;
uniform float uGain;
void main() {
    gl_FragColor = vec4(min(texture2D(sTex, (uXf * vec4(vUv, 0.0, 1.0)).xy).rgb * uGain, 1.0), 1.0);
}
"""

    /** The nostalgia effect. vUv is the upright output image, (0,0) = bottom-left. */
    const val EFFECT_FRAG = """#extension GL_OES_EGL_image_external : require
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
varying vec2 vUv;
uniform samplerExternalOES sTex;
uniform sampler2D sStamp;
uniform mat4 uXf;
uniform vec2 uRes;
uniform float uS;
uniform float uTime;
uniform float uSeed;
uniform float uLumaBlur;
uniform float uChromaBlur;
uniform float uChromaShift;
uniform float uSharpen;
uniform float uSat;
uniform float uContrast;
uniform float uBright;
uniform float uLift;
uniform float uFade;
uniform vec3 uTint;
uniform float uNoise;
uniform float uChromaNoise;
uniform float uGrain;
uniform float uScan;
uniform float uVignette;
uniform float uJitter;
uniform float uTracking;
uniform float uWeave;
uniform float uDust;
uniform float uFlicker;
uniform float uLeak;
uniform float uBloom;
uniform float uFringe;
uniform float uRound;
uniform float uStampOn;
uniform float uGain;

const mat3 RGB2YIQ = mat3(0.299, 0.596, 0.211, 0.587, -0.274, -0.523, 0.114, -0.322, 0.312);
const mat3 YIQ2RGB = mat3(1.0, 1.0, 1.0, 0.956, -0.272, -1.106, 0.621, -0.647, 1.703);

vec3 cam(vec2 uv) {
    uv = clamp(uv, 0.0, 1.0);
    return texture2D(sTex, (uXf * vec4(uv, 0.0, 1.0)).xy).rgb * uGain;
}
float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }
float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

void main() {
    vec2 uv = vUv;
    vec2 px = 1.0 / uRes;
    float lineH = uS / uRes.y;
    float line = floor(vUv.y / lineH);

    // --- geometry: film gate weave, tape line jitter, head-switching band, tracking bar
    if (uWeave > 0.0) {
        uv += (vec2(hash12(vec2(uSeed, 1.7)), hash12(vec2(uSeed, 9.2))) - 0.5) * vec2(0.004, 0.006) * uWeave;
    }
    if (uJitter > 0.0) {
        uv.x += (hash12(vec2(line, uSeed)) - 0.5) * 0.0016 * uJitter
              + sin(vUv.y * 40.0 + uTime * 3.0) * 0.0005 * uJitter;
    }
    float trk = 0.0;
    if (uTracking > 0.0) {
        float hb = smoothstep(lineH * 10.0, 0.0, vUv.y);
        uv.x += hb * (0.012 + 0.02 * hash12(vec2(line, uSeed * 1.3))) * uTracking;
        float cyc = fract(uTime / 30.0) / 0.3;
        float pos = 1.1 - cyc * 1.2;
        float rb = smoothstep(lineH * 6.0, 0.0, abs(vUv.y - pos)) * 0.6;
        uv.x += rb * (hash12(vec2(line, uSeed)) - 0.5) * 0.02 * uTracking;
        trk = max(hb, rb) * uTracking;
    }

    // --- luma / chroma with separate horizontal bandwidth (tape smears colour more than detail)
    float lb = uLumaBlur * uS * px.x;
    float cb = uChromaBlur * uS * px.x;
    float cs = uChromaShift * uS * px.x;
    float Y = luma(cam(uv)) * 0.4
        + (luma(cam(uv + vec2(lb, 0.0))) + luma(cam(uv - vec2(lb, 0.0)))) * 0.24
        + (luma(cam(uv + vec2(2.0 * lb, 0.0))) + luma(cam(uv - vec2(2.0 * lb, 0.0)))) * 0.06;
    vec2 cuv = uv + vec2(cs, 0.0);
    vec2 IQ = (RGB2YIQ * cam(cuv)).yz * 0.4
        + ((RGB2YIQ * cam(cuv + vec2(cb, 0.0))).yz + (RGB2YIQ * cam(cuv - vec2(cb, 0.0))).yz) * 0.24
        + ((RGB2YIQ * cam(cuv + vec2(2.0 * cb, 0.0))).yz + (RGB2YIQ * cam(cuv - vec2(2.0 * cb, 0.0))).yz) * 0.06;

    // --- edge enhancement (the halo look of old camcorders / CCD compacts)
    vec2 so = vec2(1.6 * uS * px.x, 1.2 * uS * px.y);
    float n1 = luma(cam(uv + vec2(so.x, 0.0)));
    float n2 = luma(cam(uv - vec2(so.x, 0.0)));
    float n3 = luma(cam(uv + vec2(0.0, so.y)));
    float n4 = luma(cam(uv - vec2(0.0, so.y)));
    float nAvg = (n1 + n2 + n3 + n4) * 0.25;
    Y += (Y - nAvg) * uSharpen;

    float nMax = max(max(n1, n2), max(n3, n4));
    float fr = uFringe * smoothstep(0.82, 0.98, nMax) * (1.0 - smoothstep(0.5, 0.85, Y));

    vec3 c = YIQ2RGB * vec3(Y, IQ * uSat);
    c += vec3(0.55, 0.15, 0.85) * fr * 0.35;

    if (uBloom > 0.0) {
        vec2 bo = 7.0 * uS * px;
        vec3 b = cam(uv + bo) + cam(uv - bo) + cam(uv + vec2(bo.x, -bo.y)) + cam(uv + vec2(-bo.x, bo.y));
        c += max(b * 0.25 - 0.6, 0.0) * uBloom * 1.6;
    }

    // --- colour grade
    c = (c - 0.5) * uContrast + 0.5 + uBright;
    c *= uTint;
    c = mix(c, vec3(luma(c)) * vec3(1.06, 1.0, 0.86), uFade);
    c = clamp(c, 0.0, 1.0);
    c = c * (1.0 - uLift) + uLift;

    // --- burned-in date
    if (uStampOn > 0.5) {
        vec4 st = texture2D(sStamp, vec2(clamp(uv.x, 0.0, 1.0), 1.0 - clamp(uv.y, 0.0, 1.0)));
        c = c * (1.0 - st.a) + st.rgb;
    }

    // --- lens / film artefacts
    float vd = length((vUv - 0.5) * 2.0);
    c *= 1.0 - uVignette * smoothstep(0.55, 1.45, vd);

    if (uLeak > 0.0) {
        float t = uTime * 0.07;
        vec2 lp = vec2(1.05, 0.5 + 0.45 * sin(t * 1.3 + 1.0));
        float l = smoothstep(0.75, 0.0, distance(vUv, lp)) * (0.6 + 0.4 * sin(t * 2.1));
        vec3 lc = vec3(1.0, 0.42, 0.12) * l * uLeak;
        c = 1.0 - (1.0 - c) * (1.0 - lc);
    }

    if (uDust > 0.0) {
        vec2 grid = vec2(36.0, 27.0);
        vec2 cell = floor(vUv * grid);
        float h = hash12(cell + uSeed * 7.13);
        if (h > 1.0 - 0.004 * uDust) {
            vec2 ctr = (cell + 0.25 + 0.5 * vec2(hash12(cell + 3.1 + uSeed), hash12(cell + 5.7 + uSeed))) / grid;
            vec2 dd = (vUv - ctr) * uRes / uS;
            float r = 1.0 + 2.5 * hash12(cell + 9.9 + uSeed);
            c *= 1.0 - 0.85 * smoothstep(r, r * 0.4, length(dd));
        }
        float sk = floor(uTime * 2.5);
        if (hash12(vec2(sk, 4.2)) < 0.45 * uDust) {
            float sx = 0.1 + 0.8 * hash12(vec2(sk, 8.4)) + 0.002 * sin(uTime * 20.0);
            float w = abs(vUv.x - sx) * uRes.x / uS;
            c += 0.18 * smoothstep(1.2, 0.0, w) * (0.6 + 0.4 * hash12(vec2(line, sk)));
        }
    }

    if (uFlicker > 0.0) {
        c *= 1.0 + (hash12(vec2(uSeed, 3.3)) - 0.5) * uFlicker;
    }

    if (uGrain > 0.0) {
        vec2 gp = floor(gl_FragCoord.xy / max(uS * 1.2, 1.0));
        float g = hash12(gp + uSeed * 13.7) + hash12(gp + uSeed * 17.3 + 50.0) - 1.0;
        float lm = luma(c);
        c += g * uGrain * (0.35 + 1.3 * lm * (1.0 - lm));
    }

    if (uNoise > 0.0 || uChromaNoise > 0.0) {
        vec2 np = floor(gl_FragCoord.xy / max(uS, 1.0));
        vec2 npc = floor(np / vec2(3.0, 1.0));
        float nl = hash12(np + uSeed * 3.17) - 0.5;
        vec2 nc = vec2(hash12(npc + uSeed * 5.1), hash12(npc + uSeed * 6.3)) - 0.5;
        vec3 nrgb = YIQ2RGB * vec3(nl * uNoise, nc * uChromaNoise * 2.0);
        c += nrgb * (1.0 - 0.5 * luma(c));
    }

    if (trk > 0.0) {
        float sn = hash12(vec2(floor(vUv.x * uRes.x / (uS * 6.0)), line + uSeed));
        c = mix(c, vec3(sn), trk * 0.45 * step(0.55, sn));
    }

    if (uScan > 0.0) {
        c *= 1.0 - uScan * mod(line, 2.0);
    }

    if (uRound > 0.0) {
        vec2 asp = vec2(uRes.x / uRes.y, 1.0);
        vec2 p = abs(vUv - 0.5) * 2.0 * asp;
        float rr = 0.14;
        float d = length(max(p - (asp - rr), 0.0)) - rr;
        float mask = 1.0 - smoothstep(-0.035, 0.0, d);
        c *= mix(1.0, mask, uRound);
    }

    gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
}
"""
}
