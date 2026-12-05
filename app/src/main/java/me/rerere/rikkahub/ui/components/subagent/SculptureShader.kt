package me.rerere.rikkahub.ui.components.subagent

import android.graphics.RuntimeShader
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi

/** Every uniform [SculptureDisc] sets; the source test checks each one is declared. */
internal val SCULPTURE_UNIFORMS = listOf(
    "uRes", "uTime", "uForm", "uP", "uColA", "uColB", "uK", "uWork", "uNeeds", "uDone", "uRot", "uFinish", "uAA", "uPlate0", "uPlate1",
)

/**
 * Whether this phone can draw sculptures (Android 13+ and the shader builds), and the one shader
 * every disc draws with. Built once, on first use from composition (the UI thread). Sharing is
 * safe: each disc sets its uniforms in its own draw, and the draw records a snapshot of them.
 */
internal object SculptureShaderSupport {
    /** The built RuntimeShader, or null; typed Any so older Androids never load the class. */
    private val built: Any? by lazy {
        // Robolectric reports SDK 34 but has no real GPU: its render tests use the painted face.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || Build.FINGERPRINT == "robolectric") {
            null
        } else {
            runCatching { RuntimeShader(SCULPTURE_AGSL) }
                .onFailure { Log.w("SculptureShader", "the sculpture shader did not build; teammates get painted faces", it) }
                .getOrNull()
        }
    }

    val available: Boolean get() = built != null

    /** The shared shader; only once [available]. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun shader(): RuntimeShader = built as RuntimeShader
}

/**
 * A small ceramic sculpture, raymarched: form 0 spark, 1 pebble, 2 ring, 3 stone; finish 0 satin,
 * 1 speckled, 2 gold seams. uK / uNeeds / uDone are the working, needs-you and done amounts (0..1),
 * already eased by the caller. uWork is the clock integrated over uK, so a speed change never jumps
 * a phase. Output is premultiplied. Colours come in as sRGB 0..1.
 */
internal const val SCULPTURE_AGSL = """
uniform float2 uRes;
uniform float uTime;
uniform float uForm;
uniform float4 uP;
uniform float3 uColA;
uniform float3 uColB;
uniform float uK;
uniform float uWork;
uniform float uNeeds;
uniform float uDone;
uniform float uRot;
uniform float uFinish;
uniform float uAA;
uniform float3 uPlate0;
uniform float3 uPlate1;

float hash3(float3 p) { p = fract(p * 0.3183099 + 0.1); p *= 17.0; return fract(p.x * p.y * p.z * (p.x + p.y + p.z)); }
float hash2(float2 p) { return fract(sin(dot(p, float2(127.1, 311.7))) * 43758.5453); }
float noise3(float3 x) {
    float3 i = floor(x);
    float3 f = fract(x);
    f = f * f * (3.0 - 2.0 * f);
    float a = mix(mix(hash3(i), hash3(i + float3(1.0, 0.0, 0.0)), f.x), mix(hash3(i + float3(0.0, 1.0, 0.0)), hash3(i + float3(1.0, 1.0, 0.0)), f.x), f.y);
    float b = mix(mix(hash3(i + float3(0.0, 0.0, 1.0)), hash3(i + float3(1.0, 0.0, 1.0)), f.x), mix(hash3(i + float3(0.0, 1.0, 1.0)), hash3(i + float3(1.0, 1.0, 1.0)), f.x), f.y);
    return mix(a, b, f.z);
}
float smin(float a, float b, float k) { float h = clamp(0.5 + 0.5 * (b - a) / k, 0.0, 1.0); return mix(b, a, h) - k * h * (1.0 - h); }
float2x2 rot(float a) { float c = cos(a); float s = sin(a); return float2x2(c, -s, s, c); }
float sdCapsule(float3 p, float3 a, float3 b, float r1, float r2) {
    float3 pa = p - a; float3 ba = b - a;
    float h = clamp(dot(pa, ba) / dot(ba, ba), 0.0, 1.0);
    return length(pa - ba * h) - mix(r1, r2, h);
}
float3 toObj(float3 p) {
    if (uForm < 0.5) { p.xy = rot(uRot) * p.xy; p.xz = rot(0.45 * sin(uTime * 0.45 + uP.z)) * p.xz; p.yz = rot(0.15) * p.yz; }
    else if (uForm < 1.5) { p.xz = rot(uRot) * p.xz; p.yz = rot(0.3) * p.yz; }
    else if (uForm < 2.5) { p.yz = rot(1.05) * p.yz; p.xz = rot(uRot * 0.6) * p.xz; }
    else { p.xz = rot(uRot) * p.xz; p.yz = rot(0.25) * p.yz; }
    return p;
}
float mapSpark(float3 p) {
    float n = uP.x;
    float d = length(p) - 0.27;
    for (int i = 0; i < 10; i++) {
        float fi = float(i);
        if (fi >= n) { break; }
        float a = fi / n * 6.2831853 + uP.y;
        float lj = 0.62 + 0.32 * fract(sin(fi * 12.9898 + uP.z * 78.233) * 43758.5453);
        float wave = mix(1.0, 0.68 + 0.38 * (0.5 + 0.5 * sin(uTime * 5.0 - fi / n * 12.5663706)), uK);
        float tilt = 0.32 * sin(fi * 2.3 + uP.z);
        float3 dir = normalize(float3(cos(a), sin(a), tilt));
        d = smin(d, sdCapsule(p, float3(0.0), dir * lj * wave, 0.16, 0.075), 0.13);
    }
    return d;
}
float mapPebble(float3 p) {
    float d = 100000.0;
    for (int i = 0; i < 4; i++) {
        float fi = float(i);
        float ph = (0.3 * uTime + 0.9 * uWork) * (0.6 + 0.25 * fi) + fi * 1.7 + uP.y;
        float sp = mix(0.3, 0.48, uK) * (1.0 - uDone * 0.55);
        float3 c = float3(cos(ph) * sp, sin(ph * 1.3 + fi) * sp * 0.7, sin(ph) * sp * 0.6);
        float r = 0.44 - fi * 0.055 + 0.05 * fract(sin((fi + uP.z) * 91.7) * 4375.5);
        d = smin(d, length(p - c) - r, 0.3);
    }
    return d;
}
float mapRing(float3 p) {
    float a = atan(p.z, p.x);
    float2 q = float2(length(p.xz) - 0.6, p.y);
    float tw = mod(uP.x, 3.0) + 1.0;
    q = rot(a * tw * 0.5 + 0.15 * uTime + 1.3 * uWork) * q;
    float2 dq = abs(q) - float2(0.2, 0.075 + 0.05 * uP.w);
    return length(max(dq, float2(0.0))) + min(max(dq.x, dq.y), 0.0) - 0.055;
}
float mapStone(float3 p) {
    float3 s = p * float3(1.0, 1.38, 1.1);
    float d = (length(s) - 0.8) / 1.38;
    return d + 0.04 * noise3(p * 2.6 + uP.z) - 0.02;
}
float map(float3 p) {
    float3 q = toObj(p);
    if (uForm < 0.5) { return mapSpark(q); }
    if (uForm < 1.5) { return mapPebble(q); }
    if (uForm < 2.5) { return mapRing(q); }
    return mapStone(q);
}
float3 calcNormal(float3 p) {
    float2 e = float2(0.0015, -0.0015);
    return normalize(e.xyy * map(p + e.xyy) + e.yyx * map(p + e.yyx) + e.yxy * map(p + e.yxy) + e.xxx * map(p + e.xxx));
}
float calcAO(float3 p, float3 n) {
    float o = 0.0; float s = 1.0;
    for (int i = 0; i < 5; i++) { float h = 0.02 + 0.07 * float(i); o += (h - map(p + n * h)) * s; s *= 0.7; }
    return clamp(1.0 - 2.0 * o, 0.0, 1.0);
}
float4 render(float2 uv) {
    float rr = length(uv);
    if (rr > 0.81) { return float4(0.0); }
    float3 ro = float3(0.0, 0.6, 3.3);
    float3 ww = normalize(float3(0.0, -0.02, 0.0) - ro);
    float3 uu = normalize(cross(ww, float3(0.0, 1.0, 0.0)));
    float3 vv = cross(uu, ww);
    float3 rd = normalize(uv.x * uu + uv.y * vv + 2.75 * ww);
    float3 col = mix(pow(uPlate0, float3(2.2)), pow(uPlate1, float3(2.2)), smoothstep(0.0, 1.0, length(uv - float2(-0.25, 0.35)) / 1.1));
    if (rd.y < 0.0) { float3 pf = ro + rd * ((-0.9 - ro.y) / rd.y); col *= 1.0 - 0.6 * exp(-max(map(pf), 0.0) * 3.2); }
    float t = 1.7; float hit = -1.0;
    for (int i = 0; i < 72; i++) {
        float h = map(ro + rd * t);
        if (h < 0.0012 * t) { hit = t; break; }
        t += h * 0.9;
        if (t > 5.0) { break; }
    }
    if (hit > 0.0) {
        float3 p = ro + rd * hit; float3 n = calcNormal(p); float3 op = toObj(p);
        float3 base = pow(uColA, float3(2.2));
        if (uFinish > 0.5 && uFinish < 1.5) { base *= 1.0 - step(0.9, hash3(floor(op * 60.0))) * 0.5; base *= 0.86 + 0.28 * noise3(op * 5.0); }
        else { base *= 0.94 + 0.12 * noise3(op * 3.0); }
        float3 l = normalize(float3(-0.55, 0.85, 0.65)); float3 v = -rd; float3 hv = normalize(l + v);
        float dif = clamp(dot(n, l) * 0.6 + 0.4, 0.0, 1.0); dif *= dif;
        float ao = calcAO(p, n);
        float fil = clamp(dot(n, normalize(float3(0.9, 0.2, 0.4))), 0.0, 1.0);
        float fre = pow(1.0 - clamp(dot(n, v), 0.0, 1.0), 4.0);
        float spe = pow(clamp(dot(n, hv), 0.0, 1.0), 36.0);
        float sky = clamp(0.5 + 0.5 * n.y, 0.0, 1.0);
        float3 c = base * (1.3 * dif * float3(1.0, 0.95, 0.88) + 0.28 * sky * float3(0.75, 0.8, 0.9) + 0.18 * fil * float3(0.9, 0.75, 0.7)) * ao;
        c += spe * 0.32 * float3(1.0, 0.96, 0.9) * ao;
        c += fre * 0.4 * pow(uColB, float3(2.2)) * ao;
        c += base * 0.3 * uK * (0.5 + 0.5 * sin(uTime * 5.0 + length(op) * 9.0));
        if (uFinish > 1.5) {
            float seam = 1.0 - smoothstep(0.014, 0.034, abs(noise3(op * 2.4 + uP.z * 5.0) - 0.5));
            float gs = pow(clamp(dot(n, hv), 0.0, 1.0), 60.0);
            float shimmer = 0.8 + 0.45 * uK * (0.5 + 0.5 * sin(uTime * 4.0 + op.y * 10.0 + op.x * 6.0));
            float3 gc = pow(float3(0.92, 0.75, 0.4), float3(2.2)) * (0.4 + 1.1 * dif) * shimmer + gs * 1.4 * float3(1.0, 0.9, 0.7);
            c = mix(c, gc, seam);
        }
        col = mix(c, c * float3(1.5, 1.05, 0.45), uNeeds * 0.45 * (0.5 + 0.5 * sin(uTime * 4.0)));
    }
    return float4(col, 1.0 - smoothstep(0.788, 0.8, rr));
}
half4 main(float2 fragCoord) {
    float2 fc = float2(fragCoord.x, uRes.y - fragCoord.y);
    float3 acc = float3(0.0); float aa = 0.0;
    if (uAA > 0.5) {
        for (int j = 0; j < 2; j++) {
            for (int i = 0; i < 2; i++) {
                float4 s = render(((fc + (float2(float(i), float(j)) - 0.5) * 0.5) * 2.0 - uRes) / uRes.y);
                acc += s.rgb * s.a; aa += s.a;
            }
        }
        acc *= 0.25; aa *= 0.25;
    } else {
        float4 s = render((fc * 2.0 - uRes) / uRes.y);
        acc = s.rgb * s.a; aa = s.a;
    }
    float3 lin = aa > 0.0 ? acc / aa : float3(0.0);
    float3 c = pow(max(lin, float3(0.0)), float3(1.0 / 2.2));
    c += (hash2(fc) - 0.5) / 255.0;
    return half4(half3(c * aa), half(aa));
}
"""
