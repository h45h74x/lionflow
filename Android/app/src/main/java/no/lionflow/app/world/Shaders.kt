package no.lionflow.app.world

/** What the graphics chip does with every corner and every dot (GLSL ES 3.00). Places are metres from the car: x east, y north, z up. */
internal object Shaders {
    private const val HEAD = "#version 300 es\nprecision highp float;\nprecision highp int;\nprecision highp sampler2D;\nprecision highp sampler2DShadow;\n"

    /** Light, shadow, haze and the last touch to a colour: the same for all. */
    private const val LIGHT = """
uniform vec3 uEye; uniform vec3 uFwd;
uniform vec3 uSun; uniform vec3 uSunCol; uniform vec3 uAmbUp; uniform vec3 uAmbLow;
uniform vec3 uSkyTop; uniform vec3 uSkyLow; uniform vec3 uGlow;
uniform float uHaze; uniform float uNight; uniform vec2 uDir; uniform float uBeam;
uniform mat4 uShadowM; uniform float uShadowOn; uniform float uShadowDot; uniform sampler2DShadow uShadow;
uniform sampler2D uNoise;

vec3 sky(vec3 d) {
  float h = clamp(d.z, 0., 1.);
  vec3 c = mix(uSkyLow, uSkyTop, 1. - pow(1. - h, 3.2));
  float s = max(dot(normalize(d), uSun), 0.);
  return c + uGlow * (pow(s, 6.) * .28 + pow(s, 60.) * .35) * (1. - h * .4);
}
float shade(vec3 p, vec3 n) {
#ifdef LITE
  return 1.;
#else
  if (uShadowOn < .5) return 1.;
  vec3 q = (uShadowM * vec4(p + n * .22, 1.)).xyz * .5 + .5;
  vec2 e = min(q.xy, 1. - q.xy); float edge = smoothstep(0., .06, min(e.x, e.y));
  if (edge <= 0. || q.z >= 1.) return 1.;
  float t = uShadowDot; q.z -= .0009;
  float s = texture(uShadow, q + vec3(-.7, -.7, 0.) * t) + texture(uShadow, q + vec3(.9, -.5, 0.) * t) + texture(uShadow, q + vec3(-.5, .9, 0.) * t) + texture(uShadow, q + vec3(.7, .7, 0.) * t);
  return mix(1., s * .25, edge);
#endif
}
vec3 lamps(vec3 p, vec3 n) {
  if (uNight < .02) return vec3(0.);
  float f = dot(p.xy, uDir); float l = dot(p.xy, vec2(uDir.y, -uDir.x));
  float b = smoothstep(1.5, 9., f) * exp(-f / 46.) * exp(-l * l / (3. + f * f * .055)) * exp(-max(p.z - 1., 0.) * .35);
  return vec3(1., .94, .82) * b * uBeam * 1.5 * uNight * (.55 + .45 * max(dot(n, normalize(vec3(-uDir, .35))), 0.));
}
vec3 lit(vec3 col, vec3 p, vec3 n) {
  float d = max(dot(n, uSun), 0.);
  vec3 l = mix(uAmbLow, uAmbUp, n.z * .5 + .5) + uSunCol * (d > 0. ? d * shade(p, n) : 0.) + lamps(p, n);
  return col * l;
}
vec3 haze(vec3 c, vec3 p) {
  vec3 v = p - uEye; float d = length(v); vec3 w = v / max(d, .001);
  float f = 1. - exp(-pow(d * uHaze, 1.35));
  return mix(c, sky(vec3(w.xy, max(w.z, .015))), clamp(f, 0., 1.));
}
vec4 done(vec3 c, float a) {
  c = max(c, 0.) * .56;
  c = (c * (2.51 * c + .03)) / (c * (2.43 * c + .59) + .14);
  c = pow(clamp(c, 0., 1.), vec3(1. / 2.2));
  float l = dot(c, vec3(.30, .59, .11));
  c = mix(vec3(l), c, 1.07); c = mix(c, c * c * (3. - 2. * c), .28);
  c += mix(vec3(-.012, .000, .022), vec3(.016, .006, -.014), smoothstep(.15, .75, l));
  return vec4(clamp(c, 0., 1.), a);
}
vec3 lin(vec3 c) { return c * c * (c * .3 + .7); }
"""

    /** Makes way for the car: what stands between it and the eye is drawn with holes. */
    private const val HOLE = """
uniform vec4 uHole;
void seeThrough(vec3 p) {
  float v = dot(p - uEye, uFwd);
  float a = smoothstep(3., 13., v);
  if (v < uHole.w) a = min(a, smoothstep(.55, 1.35, length((gl_FragCoord.xy - uHole.xy) * vec2(1., 1.15)) / uHole.z) + .10);
  if (a > .995) return;
  int x = int(gl_FragCoord.x) & 3; int y = int(gl_FragCoord.y) & 3;
  int b[16] = int[16](0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5);
  if (a < (float(b[y * 4 + x]) + .5) / 16.) discard;
}
"""

    /** Lies on the ground without fighting with it: as if a hair closer to the eye. */
    private const val ONTOP = """
uniform mat4 uVP; uniform vec3 uEye;
vec4 onTop(vec3 p, float k) { vec4 a = uVP * vec4(p, 1.); vec4 b = uVP * vec4(mix(p, uEye, k), 1.); a.z = b.z / b.w * a.w; return a; }
"""

    const val GROUND_V = HEAD + """
layout(location=0) in vec3 aPos; layout(location=1) in vec4 aDir;
uniform mat4 uVP; uniform vec3 uTile; uniform float uScale; uniform float uSize;
out vec3 vP; out vec3 vN; out vec2 vUv; out vec2 vL;
void main() { vP = vec3(aPos.xy * uScale, aPos.z) + uTile; vN = aDir.xyz; vUv = vec2(aPos.x, -aPos.y) / uSize; vL = aPos.xy; gl_Position = uVP * vec4(vP, 1.); }
"""

    const val GROUND_F = HEAD + LIGHT + """
in vec3 vP; in vec3 vN; in vec2 vUv; in vec2 vL;
uniform sampler2D uMap; uniform float uPhoto; uniform float uFar; uniform float uTime;
out vec4 o;
void main() {
  vec4 g = texture(uMap, vUv);
  vec3 n = normalize(vN);
  vec3 col = lin(g.rgb);
  float dist = length(vP - uEye);
  if (uPhoto < .5) {
    // Grass and earth: rough close by, wide patches further off.
    float near = exp(-dist / 90.); vec4 b = texture(uNoise, vL / 61.);
#ifdef LITE
    vec4 a = texture(uNoise, vL / 9.); vec4 c = b.gbar;
#else
    vec4 a = texture(uNoise, vL / 9.); vec4 c = texture(uNoise, vL / 487.);
#endif
    float green = clamp((col.g - max(col.r, col.b)) * 14., 0., 1.);
    col *= 1. + (a.r - .5) * .55 * near + (b.g - .5) * .42 + (c.b - .5) * .38;
    col = mix(col, col * vec3(1.09, 1.01, .82), (c.r - .4) * .9 * green);
    // Rows in the fields, seen close by.
    float corn = clamp((col.r - col.g * .93) * 16., 0., 1.) * clamp((col.g - col.b * 1.35) * 12., 0., 1.);
    float rowAt = vL.x * .55 + vL.y * .835 + b.r * 1.2; float re = fwidth(rowAt) / 1.7;
    col *= 1. - corn * .30 * smoothstep(.45, .12, re) * smoothstep(.30, .55, abs(fract(rowAt / 1.7) - .5) * 2.);
    // Tufts of grass.
#ifndef LITE
    col *= 1. + green * (texture(uNoise, vL / 2.3).a - .5) * .60 * exp(-dist / 38.);
#endif
    float wood = smoothstep(.062, .040, col.g) * smoothstep(.0, .012, col.g - col.b) * max(uFar, smoothstep(500., 1100., dist));
    vec4 tops = texture(uNoise, vL / 47.); col *= 1. - wood * (.55 - tops.r * .95);
    n = normalize(n + vec3((a.gb - .5) * .28 * near + (b.rb - .5) * .22 + (tops.ga - .5) * 1.5 * wood, 0.));
    // Too steep for anything to grow.
    float steep = smoothstep(.80, .66, normalize(vN).z); col = mix(col, vec3(.20, .19, .175) * (.65 + b.r * .7), steep * .9);
  } else {
    // A satellite picture is coarse close by: given a grain of its own there, so it doesn't look washed out.
    float near = exp(-dist / 75.); vec4 a = texture(uNoise, vL / 9.);
    col *= 1. + ((a.r - .5) * .62 + (texture(uNoise, vL / 2.3).a - .5) * .62) * near;
    n = normalize(n + vec3((a.gb - .5) * .26 * near, 0.));
  }
  float w = smoothstep(.42, .60, g.a);
  vec3 land = lit(col, vP, n);
  if (w > .003) {
    vec3 v = normalize(vP - uEye);
    vec2 q = texture(uNoise, vL / 23. + uTime * vec2(.010, .006)).rg + texture(uNoise, vL / 9.7 - uTime * vec2(.008, .013)).gb - 1.;
    float calm = 1. / (1. + dist * .006);
    vec3 wn = normalize(vec3(q * .16 * calm, 1.));
    vec3 r = reflect(v, wn); r.z = abs(r.z);
    float f = .04 + .96 * pow(1. - max(dot(-v, wn), 0.), 5.);
    vec3 deep = (uPhoto > .5 ? col * .8 : vec3(.012, .062, .085)) * (uAmbUp + uSunCol * .28);
    float s = pow(max(dot(r, uSun), 0.), 240.) * shade(vP, vec3(0., 0., 1.));
    vec3 water = mix(deep, sky(r), clamp(f, 0., .85)) + uSunCol * s * 1.6 + lamps(vP, vec3(0., 0., 1.)) * .04;
    // A light edge along the shore.
    water += (uAmbUp * .22) * smoothstep(.62, .5, g.a) * step(uPhoto, .5);
    land = mix(land, water, w);
  }
  o = done(haze(land, vP), 1.);
}
"""

    const val ROAD_V = HEAD + ONTOP + """
layout(location=0) in vec3 aPos; layout(location=1) in vec2 aOut; layout(location=2) in vec4 aTex; layout(location=3) in vec4 aKind;
uniform vec3 uTile; uniform float uScale; uniform float uGrow; uniform float uDot; uniform float uLift;
out vec3 vP; out vec4 vT; flat out vec4 vK; out float vW; out float vThin;
void main() {
  vec3 c = vec3(aPos.xy * uScale, aPos.z) + uTile;
  float d = distance(c, uEye) * uDot;
  float half0 = aTex.z + uGrow;
  // Never thinner than a dot far away; small paths fade away instead.
  float w = aTex.z > 2.2 ? max(half0, min(d * .75, half0 * 2.6)) : half0;
  vThin = aTex.z > 2.2 ? 1. : clamp(half0 / (d * .55), 0., 1.);
  c.xy += aOut * w * uScale;
  vP = c; vT = vec4(aTex.x * w, aTex.y, aTex.z, aTex.w); vK = floor(aKind * 255. + .5); vW = w;
  gl_Position = onTop(c, uLift);
}
"""

    const val ROAD_F = HEAD + LIGHT + """
in vec3 vP; in vec4 vT; flat in vec4 vK; in float vW; in float vThin;
uniform float uEdge; uniform float uPhoto; uniform vec3 uCentre;
out vec4 o;
float band(float x, float w, float e) { return clamp((w * .5 - abs(x)) / e + .5, 0., 1.) * min(1., w / e); }
void main() {
  float x = vT.x; float e = max(fwidth(vT.x), .004); float ea = max(fwidth(vT.y), .01);
  vec4 a = texture(uNoise, vP.xy / 5. + vT.zz); vec4 b = texture(uNoise, vec2(vT.y / 31., x / 6.));
  vec3 col; float al = vThin;
  if (uEdge > .5) {
    if (vK.x > 2.5) col = vec3(.17, .155, .14) * (.6 + a.r * .9);        // ballast under a railway
    else if (vK.x > 1.5) { o = vec4(0.); discard; }
    else col = vK.x > .5 ? vec3(.23, .20, .155) * (.8 + a.g * .4) : vec3(.200, .194, .174) * (.72 + a.g * .55);
    col *= .72 + .28 * smoothstep(.0, .35, abs(x) - vT.z);
  } else if (vK.x > 2.5) {
    // Rails and sleepers.
    float s = band(abs(x) - .72, .10, e); float t = band(fract(vT.y / .7) * .7 - .35, .26, ea) * step(abs(x), 1.25) * clamp(1.2 - ea * 2., 0., 1.);
    col = mix(mix(vec3(.16, .148, .135) * (.6 + a.r * .9), vec3(.10, .085, .07), t), vec3(.42, .43, .45), s);
    al *= smoothstep(1.5, 1.42, abs(x));
  } else if (vK.x > 1.5) col = vec3(.30, .275, .235) * (.85 + a.g * .3);
  else if (vK.x > .5) { col = vec3(.255, .222, .172) * (.75 + a.r * .5); col *= 1. - .22 * band(abs(x) - .72, .5, e); }
  else {
    col = vec3(.076, .078, .084) * (.72 + a.r * .42 + b.g * .22);
    // Worn a little lighter where the wheels go.
    float lane = vK.y > 1.5 ? vT.z * .5 : 0.; col *= 1. + .13 * band(abs(abs(x) - lane) - .78, .55, max(e, .3));
    float m = 0.; vec3 mc = vec3(.72); float on = vT.w;
    if (vK.y > 1.5 && vK.y < 2.5) {
      float dash = band(fract(vT.y / 12.) * 12. - 6., 5., ea);
      float c = band(x, .17, e) * dash * on; m = max(m, c); mc = mix(mc, uCentre, step(.001, c));
      m = max(m, band(abs(x) - (vT.z - .42), .15, e) * on);
    } else if (vK.y > 2.5) {
      m = band(abs(x) - (vT.z - .55), .18, e) * on;
      if (vK.y < 3.5) m = max(m, band(x, .16, e) * band(fract(vT.y / 12.) * 12. - 6., 4., ea) * on);
    }
    col = mix(col, mc, m * .88);
  }
  if (uPhoto > .5) al *= uEdge > .5 ? .35 : .80;
  vec3 c = lit(col, vP, vec3(0., 0., 1.));
  // Wet-looking shine towards the light.
  vec3 v = normalize(vP - uEye); float f = pow(1. - max(-v.z, 0.), 5.); c += sky(reflect(v, vec3(0., 0., 1.))) * f * .16 * (1. - uEdge) * step(vK.x, .5);
  o = done(haze(c, vP), al);
}
"""

    const val SOLID_V = HEAD + """
layout(location=0) in vec3 aPos; layout(location=1) in vec4 aDir; layout(location=2) in vec2 aUv; layout(location=3) in vec4 aCol; layout(location=4) in float aTop;
uniform mat4 uVP; uniform vec3 uTile; uniform float uScale; uniform vec2 uRise;
out vec3 vP; flat out vec3 vN; out vec2 vUv; flat out vec4 vC; flat out float vM; flat out float vTop;
void main() {
  vP = vec3(aPos.xy * uScale, aPos.z) + uTile;
  // Grows out of the ground where the world begins, so nothing pops up.
  float r = uRise.x * smoothstep(uRise.y, uRise.y * .82, length(vP.xy));
  vP.z -= max(aUv.y, 0.) * (1. - r);
  vN = aDir.xyz; vUv = aUv; vC = aCol; vM = floor(aDir.w * 127. + .5); vTop = aTop;
  gl_Position = uVP * vec4(vP, 1.);
}
"""

    const val SOLID_F = HEAD + LIGHT + HOLE + """
in vec3 vP; flat in vec3 vN; in vec2 vUv; flat in vec4 vC; flat in float vM; flat in float vTop;
out vec4 o;
float rnd(vec2 p) { return fract(sin(dot(p, vec2(12.9898, 78.233))) * 43758.5453); }
void main() {
  seeThrough(vP);
  vec3 n = normalize(vN); vec3 col = lin(vC.rgb); float seed = floor(vC.a * 255. + .5);
  vec3 glow = vec3(0.);
  // A house as a plain block: only its shape, a little darker towards the ground.
  if (vM > 4.5) {
    vec3 c = lit(col * (n.z > .5 ? 1. : .70 + .30 * smoothstep(-1., 7., vUv.y)), vP, n) + col * uNight * .04;
    // Grey in blue shade and yellow sun too.
    o = done(haze(mix(vec3(dot(c, vec3(.30, .55, .15))), c, .22), vP), 1.); return;
  }
  if (vM > 3.5) { o = done(haze(vec3(1., .80, .50) * 1.5, vP), 1.); return; }
  if (vM > 2.5) { if (dot(n, vP - uEye) > 0.) discard; o = done(haze(vec3(.004) + vec3(.9, .6, .3) * uNight * .03, vP), 1.); return; }
  if (vM < .5) {
    float up = vUv.y; float r1 = rnd(vec2(seed, 1.)); float r2 = rnd(vec2(seed, 2.)); float r3 = rnd(vec2(seed, 3.));
    vec4 a = texture(uNoise, vec2(vUv.x / 9., up / 11.) + seed); col *= .90 + a.g * .20;
    // Closer to the ground less light gets in.
    float low = .66 + .34 * smoothstep(-.5, 4.5, up);
    // Small houses, blocks of flats and offices have windows of their own kinds.
    float house = step(vTop, 6.5); float office = step(14., vTop) * step(.62, r3); float shop = step(8., vTop) * step(r2, .7) * step(up, 3.3);
    float tall = mix(3.05, vTop / max(1., floor(vTop / 3.2)), step(4., vTop));
    vec2 cell = vec2(mix(mix(2.3 + r1 * 1.0, 1.55, office), mix(3.1, 4.2, shop), max(house, shop)), house > .5 ? 2.75 : tall);
    vec2 half1 = mix(mix(vec2(.21 + .07 * r2, .25), vec2(.46, .37), office), mix(vec2(.17, .21), vec2(.44, .40), shop), max(house, shop));
    vec2 q = vUv / cell; vec2 fr = fract(q) - vec2(.5, mix(.53, .47, shop)); vec2 id = floor(q);
    vec2 e = fwidth(q); float fade = smoothstep(.62, .22, max(e.x, e.y));
    float in0 = step(.35, up) * step(up, vTop - .45);
    vec2 b = smoothstep(half1 + e * .7, half1 - e * .7, abs(fr)); float win = b.x * b.y * in0;
    vec2 f1 = vec2(.12, .11) / cell; vec2 b2 = smoothstep(half1 + f1 + e * .7, half1 + f1 - e * .7, abs(fr)); float frame = b2.x * b2.y * in0 * (1. - office) * (1. - shop);
    // Bars across the panes, a sill under them, a line at every floor, and an edge along the roof.
    float bar = max(smoothstep(.022 / cell.x * 2.6 + e.x, .0, abs(fr.x)), office * smoothstep(.05 + e.y, .0, abs(abs(fr.y) - .30)));
    float sill = b2.x * smoothstep(.030 + e.y, .0, abs(fr.y + half1.y + f1.y * .8)) * in0 * (1. - office);
    float line = smoothstep(.035 + e.y, .0, abs(fract(q.y) - .02)) * step(1.5, up) * (1. - house) * .6;
    float eave = smoothstep(vTop - .55, vTop - .45, up) * (1. - house);
    col = mix(col, col * 1.22 + .015, clamp(frame * (1. - win) + sill + eave * .8, 0., 1.) * fade); col *= 1. - .22 * line * fade;
    if (house > .5) col *= 1. - .10 * smoothstep(.55, .95, fract(up * 5.2)) * smoothstep(1.2, .3, fwidth(up * 5.2));   // boards
    vec3 v = normalize(vP - uEye); vec3 r = reflect(v, n); float f = .10 + .80 * pow(1. - abs(dot(v, n)), 3.);
    // Each pane hangs a little differently and shows its own piece of the sky; some have the curtains drawn.
    vec2 w = vec2(rnd(id + seed), rnd(id.yx + seed * 1.3)) - .5; float open = step(.28, rnd(id * 1.7 + seed));
    vec3 room = mix(vec3(.17, .16, .145) * uAmbUp, vec3(.010, .013, .017) * (uAmbUp + .15), max(open, office));
    vec3 glass = mix(room, sky(normalize(vec3(r.xy + w * .10, abs(r.z) + .10 + w.y * .12))) * .85, f);
    float on = step(rnd(id + seed * 1.7), mix(mix(.34, .55, office), .85, shop)); vec3 warm = mix(vec3(1., .58, .24), vec3(1., .86, .62), max(rnd(id.yx + seed), office * .9));
    glow = warm * on * uNight * (.50 + .75 * rnd(id * 1.3 + seed)) * (1. - .5 * abs(fr.y) / half1.y);
    vec3 wall = lit(col * low, vP, n); vec3 pane = mix(glass + glow, wall * .55, bar * .8 * (1. - shop));
    float mean = 4. * half1.x * half1.y * in0;
    vec3 far = mix(wall, glass, mean * .8) + warm * uNight * mean * mix(.22, .40, office);
    o = done(haze(mix(far, mix(wall, pane, win), fade), vP), 1.); return;
  }
  vec4 a = texture(uNoise, vP.xy / 7. + vP.z / 5. + seed);
  if (vM > .5 && vM < 1.5) {
    if (n.z < .97) {
      // Rows of tiles on a pitched roof, seen when close.
      float t = fract(vUv.y * 2.6); float e = fwidth(vUv.y * 2.6); col *= 1. - .28 * smoothstep(.22, .0, t) * smoothstep(.6, .15, e);
      col *= .86 + a.r * .28;
    } else col *= .80 + a.r * .34;
  } else col *= .84 + a.g * .32;
  o = done(haze(lit(col, vP, n), vP), 1.);
}
"""

    const val TREE_V = HEAD + """
layout(location=0) in vec3 aPos; layout(location=1) in vec4 aDir; layout(location=2) in vec4 aCol; layout(location=3) in vec4 aAt; layout(location=4) in vec4 aTint;
uniform mat4 uVP; uniform vec3 uTile; uniform float uScale; uniform vec2 uReach; uniform float uRise; uniform vec3 uEye0;
out vec3 vP; out vec3 vN; flat out vec3 vC; out float vUp;
void main() {
  vec3 at = vec3(aAt.xy * uScale, aAt.z) + uTile;
  float d = distance(at.xy, uEye0.xy);
  float k = aAt.w * smoothstep(uReach.y, uReach.y * .8, d) * uRise * step(uReach.x, d);
  float a = aTint.a * 6.2832; float s = sin(a); float c = cos(a);
  vec3 p = vec3(aPos.x * c - aPos.y * s, aPos.x * s + aPos.y * c, aPos.z) * k;
  vN = vec3(aDir.x * c - aDir.y * s, aDir.x * s + aDir.y * c, aDir.z); vP = at + p; vC = aCol.rgb * aTint.rgb; vUp = aPos.z;
  gl_Position = uVP * vec4(vP, 1.);
}
"""

    const val TREE_F = HEAD + LIGHT + HOLE + """
in vec3 vP; in vec3 vN; flat in vec3 vC; in float vUp;
out vec4 o;
void main() {
  seeThrough(vP);
  vec3 n = normalize(vN); vec3 col = lin(vC) * (.50 + .75 * vUp) * (1. + uNight * .5);
#ifndef LITE
  vec3 v = normalize(vP - uEye); float d = length(vP - uEye); float near = smoothstep(230., 60., d);
  vec4 q = texture(uNoise, vec2(vP.x + vP.y * .7, vP.z * 1.15 + vP.y * .4) * .21); vec4 q2 = texture(uNoise, vec2(vP.y - vP.x * .6, vP.z * .9 - vP.x * .3) * .52);
  // Leaves and needles: ragged at the edge, light and dark among them.
  float leaf = q.r * .55 + q2.g * .45; if (vUp > .22 && leaf * near > .34 + abs(dot(n, v)) * 1.15) discard;
  col *= mix(1., .42 + leaf * 1.20, .45 + .55 * near); n = normalize(n + (vec3(q.g, q2.r, q2.b) - .5) * (1.1 * near));
#endif
  // Light comes a little through the leaves.
  float t = max(dot(-n, uSun), 0.) * .22;
  o = done(haze(lit(col, vP, normalize(n + vec3(0., 0., .35))) + col * uSunCol * t * vec3(1.1, 1.15, .45), vP), 1.);
}
"""

    /** The lamps' posts; at night their light on the ground and around the lamp. */
    const val LAMP_V = HEAD + """
layout(location=0) in vec3 aPos; layout(location=1) in vec4 aDir; layout(location=2) in vec4 aCol; layout(location=3) in vec4 aAt;
uniform mat4 uVP; uniform vec3 uTile; uniform float uScale; uniform float uReach;
out vec3 vP; out vec3 vN; flat out vec3 vC; flat out float vL;
void main() {
  vec3 at = vec3(aAt.xy * uScale, aAt.z) + uTile; float s = sin(aAt.w); float c = cos(aAt.w);
  float k = step(length(at.xy), uReach);
  vP = at + vec3(aPos.x * c - aPos.y * s, aPos.x * s + aPos.y * c, aPos.z) * k; vN = vec3(aDir.x * c - aDir.y * s, aDir.x * s + aDir.y * c, aDir.z);
  vC = aCol.rgb; vL = floor(aDir.w * 127. + .5); gl_Position = uVP * vec4(vP, 1.);
}
"""
    const val LAMP_F = HEAD + LIGHT + HOLE + """
in vec3 vP; in vec3 vN; flat in vec3 vC; flat in float vL;
out vec4 o;
void main() { seeThrough(vP); vec3 c = lit(lin(vC), vP, normalize(vN)); if (vL > .5) c += vec3(1., .80, .50) * uNight * 2.2; o = done(haze(c, vP), 1.); }
"""

    const val POOL_V = HEAD + ONTOP + """
layout(location=0) in vec2 aPos; layout(location=3) in vec4 aAt;
uniform vec3 uTile; uniform float uScale; uniform float uReach; uniform float uUp; uniform vec3 uRight; uniform vec3 uTop; uniform float uDot;
out vec2 vQ; out float vF;
void main() {
  vec3 at = vec3(aAt.xy * uScale, aAt.z) + uTile + vec3(cos(aAt.w), sin(aAt.w), 0.) * 1.5;
  float d = length(at.xy); vQ = aPos; vF = smoothstep(uReach, uReach * .6, d);
  if (uUp < .5) gl_Position = onTop(at + vec3(aPos * 13., 0.05), .013);
  else { vec3 p = at + vec3(0., 0., 6.9); float r = max(.9, distance(p, uEye) * uDot * 3.5); gl_Position = uVP * vec4(p + (uRight * aPos.x + uTop * aPos.y) * r, 1.); }
}
"""
    const val POOL_F = HEAD + """
in vec2 vQ; in float vF; uniform float uUp; uniform float uNight; out vec4 o;
void main() { float r = length(vQ); if (r > 1.) discard; float g = uUp < .5 ? pow(1. - r, 1.7) * .26 : pow(1. - r, 2.6) * .85; o = vec4(vec3(1., .74, .42) * g * vF * uNight, 0.); }
"""

    const val ROUTE_V = HEAD + ONTOP + """
layout(location=0) in vec3 aPos; layout(location=1) in vec2 aOut; layout(location=2) in vec3 aTex;
uniform vec3 uTile; uniform float uScale; uniform float uDot; uniform float uHalf; uniform float uLift;
out vec3 vP; out vec3 vT; out float vW;
void main() {
  vec3 c = vec3(aPos.xy * uScale, aPos.z) + uTile; float d = distance(c, uEye) * uDot;
  float w = max(uHalf, d * 3.6); c.xy += aOut * w * 1.5 * uScale;
  vP = c; vT = vec3(aTex.x * 1.5, aTex.y, aTex.z); vW = w; gl_Position = onTop(c, uLift);
}
"""
    const val ROUTE_F = HEAD + LIGHT + """
in vec3 vP; in vec3 vT; in float vW;
uniform vec3 uCol; uniform vec3 uBack; uniform float uClear; uniform float uAlong; uniform float uGhost; uniform float uDeep; uniform float uEnd;
out vec4 o;
void main() {
  float x = abs(vT.x); float e = max(fwidth(vT.x), .002);
  float in0 = clamp((1. - x) / e + .5, 0., 1.);
  float past = smoothstep(uAlong + 1., uAlong - 1., vT.y);
  vec3 col = mix(uCol, uBack, past);
  // Brighter along the edges, with arrows showing the way.
  float rim = smoothstep(.70, .92, x); float day = 1. - uNight;
  float s = fract((vT.y + x * vW * .9) / 14.); float es = max(fwidth(vT.y) / 14., .001);
  float arrow = smoothstep(0., es, s) * smoothstep(.16 + es, .16, s) * smoothstep(.86, .74, x) * smoothstep(.35, .06, es) * (1. - past);
  vec3 c = col * (.86 + .14 * x) + rim * col * .55 + rim * .06;
  c = mix(c, vec3(1.25), arrow * .80);
  c *= mix(1., .82 + .18 * shade(vP, vec3(0., 0., 1.)), day);
  float halo = exp(-max(x - 1., 0.) * 7.) * smoothstep(1.5, 1.2, x) * (1. - past);
  float a = max(in0 * mix(mix(uClear * (.80 + .20 * x), 1., max(rim, arrow)), .55, past), halo * mix(.20, .38, uNight));
  if (vT.z > .5) a *= mix(.45, 1., uDeep);                          // through a tunnel: faint from outside, clear once in it
  a *= smoothstep(uEnd, uEnd * .85, length(vP.xy)) * mix(1., .26, uGhost);
  o = done(haze(c, vP) , a);
}
"""

    const val CAR_V = HEAD + """
layout(location=0) in vec3 aPos; layout(location=1) in vec4 aDir; layout(location=2) in vec4 aCol;
uniform mat4 uVP; uniform mat4 uModel;
out vec3 vP; out vec3 vN; flat out vec3 vC; flat out float vM; out vec3 vL;
void main() { vec4 p = uModel * vec4(aPos, 1.); vP = p.xyz; vN = mat3(uModel) * aDir.xyz; vC = aCol.rgb; vM = floor(aDir.w * 127. + .5); vL = aPos; gl_Position = uVP * p; }
"""
    const val CAR_F = HEAD + LIGHT + """
in vec3 vP; in vec3 vN; flat in vec3 vC; flat in float vM; in vec3 vL;
uniform float uBrake;
out vec4 o;
void main() {
  vec3 n = normalize(vN); vec3 v = normalize(vP - uEye); vec3 r = reflect(v, n);
  float f = pow(1. - max(dot(-v, n), 0.), 5.);
  vec3 env = r.z > 0. ? sky(r) : mix(uAmbLow, uSkyLow * .35, .5 + r.z * .5);
  float s = max(dot(r, uSun), 0.);
  vec3 c;
  if (vM < .5) { c = lit(lin(vC), vP, n) + env * (.05 + .55 * f) + uSunCol * pow(s, 90.) * .7; c *= .80 + .20 * smoothstep(.1, .9, vL.z); }
  else if (vM < 1.5) c = vec3(.008, .011, .015) * (uAmbUp + uSunCol * .1) + env * (.13 + .8 * f) + uSunCol * pow(s, 300.) * 1.5;
  else if (vM < 2.5) c = lit(vec3(.014), vP, n) + env * (.02 + .16 * f);
  else if (vM < 3.5) c = lit(vec3(.36, .37, .39), vP, n) + env * .16;
  else if (vM < 4.5) c = vec3(1., .98, .92) * mix(1.1, 2.6, uNight);
  else if (vM < 5.5) c = vec3(1., .035, .02) * mix(.75, 1.5, uNight) * (1. + uBrake * 1.8);
  else c = lit(vec3(.5), vP, n) + env * .25;
  o = done(c, 1.);
}
"""
    /** The soft dark under the car. */
    const val BLOB_V = HEAD + ONTOP + """
layout(location=0) in vec2 aPos; uniform mat4 uModel; out vec2 vQ;
void main() { vQ = aPos; gl_Position = onTop((uModel * vec4(aPos * vec2(1.75, 3.1), .03, 1.)).xyz, .015); }
"""
    const val BLOB_F = HEAD + "in vec2 vQ; uniform float uDark; out vec4 o;\nvoid main() { vec2 q = abs(vQ); float d = length(max(q - vec2(.42, .62), 0.) / vec2(.58, .38)); o = vec4(0., 0., 0., uDark * smoothstep(1., .0, d)); }\n"

    const val ARROW_V = HEAD + """
layout(location=0) in vec3 aPos; layout(location=1) in vec4 aDir; layout(location=2) in vec4 aCol;
uniform mat4 uVP; uniform vec3 uTile; uniform float uScale; uniform float uUp;
out vec3 vP; out vec3 vN; flat out vec3 vC;
void main() { vP = vec3(aPos.xy * uScale, aPos.z + uUp) + uTile; vN = aDir.xyz; vC = aCol.rgb; gl_Position = uVP * vec4(vP, 1.); }
"""
    const val ARROW_F = HEAD + LIGHT + """
in vec3 vP; in vec3 vN; flat in vec3 vC; uniform float uGhost; uniform float uShow;
out vec4 o;
void main() { vec3 n = normalize(vN); float d = max(dot(n, uSun), 0.); vec3 c = lin(vC) * mix(.80 + 1.0 * d + .5 * n.z, .85 + .55 * n.z, uNight); o = done(c, uShow * mix(.97, .30, uGhost) * smoothstep(6.5, 13., length(vP.xy))); }
"""

    const val TUBE_V = HEAD + """
layout(location=0) in vec3 aPos; uniform mat4 uVP; uniform vec3 uAt; uniform float uR; uniform float uH; out float vU;
void main() { vU = aPos.z; gl_Position = uVP * vec4(uAt + vec3(aPos.xy * uR, aPos.z * uH), 1.); }
"""
    const val TUBE_F = HEAD + "in float vU; uniform vec3 uCol; uniform float uShow; out vec4 o;\nvoid main() { float a = pow(1. - vU, 1.8) * .42 * uShow; o = vec4(uCol * a, a * .35); }\n"

    /** Signs and names: always turned to the eye, always the same size on the screen. */
    const val SIGN_V = HEAD + """
layout(location=0) in vec2 aPos; uniform mat4 uVP; uniform vec3 uAt; uniform vec2 uBox; uniform vec2 uMove; out vec2 vQ;
void main() { vec4 p = uVP * vec4(uAt, 1.); p.xy += (aPos * uBox + uMove) * p.w; vQ = aPos * vec2(.5, -.5) + .5; gl_Position = p; }
"""
    const val SIGN_F = HEAD + "in vec2 vQ; uniform sampler2D uPic; uniform float uShow; out vec4 o;\nvoid main() { vec4 c = texture(uPic, vQ); o = vec4(c.rgb, c.a * uShow); }\n"

    const val SKY_V = HEAD + "layout(location=0) in vec2 aPos; uniform vec3 uF; uniform vec3 uR; uniform vec3 uU; out vec3 vD;\nvoid main() { vD = uF + uR * aPos.x + uU * aPos.y; gl_Position = vec4(aPos, 1., 1.); }\n"
    const val SKY_F = HEAD + LIGHT + """
in vec3 vD; uniform float uTime; out vec4 o;
void main() {
  vec3 d = normalize(vD); vec3 c = sky(vec3(d.xy, max(d.z, .015)));
#ifndef LEAST
  if (d.z > 0.) {
    vec2 q = d.xy / (d.z + .10);
    float n = texture(uNoise, q * .045).r * .55 + texture(uNoise, q * .13).g * .28 + texture(uNoise, q * .37).b * .17;
    float k = smoothstep(.46, .68, n) * smoothstep(.010, .13, d.z);
    vec2 t = q + normalize(uSun.xy + .001) * .55;
    float n2 = texture(uNoise, t * .045).r * .55 + texture(uNoise, t * .13).g * .28 + .085;
    float side = clamp(.55 + (n - n2) * 3.2, 0., 1.);
    vec3 cloud = mix(uAmbUp * .85 + uSkyLow * .25, uSunCol * .52 + uAmbUp * .75, side) + uGlow * pow(max(dot(d, uSun), 0.), 5.) * .6;
    c = mix(c, cloud, k * mix(.86, .22, uNight));
    float s = max(dot(d, uSun), 0.); c += uSunCol * smoothstep(.99972, .99990, s) * 6. * (1. - uNight);
    vec2 g = floor(q * 210.); float r = fract(sin(dot(g, vec2(12.9898, 78.233))) * 43758.5453);
    vec2 u = fract(q * 210.) - .5; c += vec3(.8, .88, 1.) * step(.9975, r) * smoothstep(.45, .05, length(u)) * uNight * smoothstep(.05, .3, d.z) * (1. - k) * .8;
  }
#endif
  o = done(c, 1.);
}
"""

    /** Only how far away things are, seen from the sun. */
    const val DARK_SOLID_V = HEAD + "layout(location=0) in vec3 aPos; layout(location=2) in vec2 aUv; uniform mat4 uVP; uniform vec3 uTile; uniform float uScale;\nvoid main() { gl_Position = uVP * vec4(vec3(aPos.xy * uScale, aPos.z) + uTile, 1.); }\n"
    const val DARK_TREE_V = HEAD + """
layout(location=0) in vec3 aPos; layout(location=3) in vec4 aAt; layout(location=4) in vec4 aTint; uniform mat4 uVP; uniform vec3 uTile; uniform float uScale;
void main() { float a = aTint.a * 6.2832; float s = sin(a); float c = cos(a); vec3 p = vec3(aPos.x * c - aPos.y * s, aPos.x * s + aPos.y * c, aPos.z) * aAt.w; gl_Position = uVP * vec4(vec3(aAt.xy * uScale, aAt.z) + uTile + p, 1.); }
"""
    const val DARK_CAR_V = HEAD + "layout(location=0) in vec3 aPos; uniform mat4 uVP; uniform mat4 uModel;\nvoid main() { gl_Position = uVP * uModel * vec4(aPos, 1.); }\n"
    const val DARK_F = HEAD + "void main() {}\n"

    /** The inside of a tunnel. What each corner says: metres to the right of the middle, metres over the road, metres along, and 0 the road, 1 the walls and the roof, 2 the open end. */
    const val HALL_V = HEAD + """
layout(location=0) in vec3 aPos; layout(location=1) in vec4 aTex;
uniform mat4 uVP; uniform vec3 uTile;
out vec3 vP; out vec4 vT;
void main() { vP = aPos + uTile; vT = aTex; gl_Position = uVP * vec4(vP, 1.); }
"""
    const val HALL_F = HEAD + LIGHT + """
in vec3 vP; in vec4 vT;
uniform vec4 uSize;    // half the road, half the tunnel, how high the walls stand, how high the roof is
uniform vec3 uCentre;  // the line in the middle; none when it is black
uniform float uExit;   // where it comes out, in metres along
uniform vec3 uDay;     // the light out there
uniform vec3 uCol; uniform vec3 uBand; // the route: its colour; whether it is there, metres to the right, and where the car is
out vec4 o;
float line(float x, float at, float w, float e) { return clamp((w - abs(x - at)) / e + .5, 0., 1.); }
void main() {
  vec3 dust = vec3(.060, .056, .050);
  if (vT.w > 1.5) { o = done(uExit > 1e8 ? dust : uDay * 1.5, 1.); return; }
  float x = vT.x; float z = vT.y; float s = vT.z; float es = max(fwidth(s), .001); float ex = max(fwidth(x), .001); float ez = max(fwidth(z), .001);
  bool road = vT.w < .5;
  // A lamp in the roof for every 14 metres.
  float q = mod(s, 14.) - 7.; float up = uSize.w - z; vec3 l = vec3(0.); float far = smoothstep(4., 14., es);
  for (int k = -1; k <= 1; k++) { float a = q + float(k) * 14.; float d2 = a * a * .8 + x * x * .6 + up * up + (road ? .6 : 3.5); float c = road ? up : max(abs(x) * .75, .8); l += vec3(1., .90, .74) * c * 30. / (d2 * sqrt(d2)); }
  l = mix(l, vec3(1., .90, .74) * (road ? .75 : .55), far) + vec3(.075, .080, .095);
  float n = texture(uNoise, vec2(s, road ? x : z + x) * .11).r; float n2 = texture(uNoise, vec2(s, road ? x : z - x) * .025).r;
  vec3 c; vec3 own = vec3(0.);
  if (road) {
    c = vec3(.105, .108, .115) * (.75 + .5 * n) * (.85 + .3 * n2);
    c = mix(c, vec3(.23, .23, .225), smoothstep(-ex, ex, abs(x) - uSize.x - .12));                                 // beside the road
    float paint = line(abs(x), uSize.x - .22, .075, ex); vec3 col = vec3(.72);
    float dash = mod(s, 12.); float on = mix(clamp((3. - dash) / es + .5, 0., 1.) * clamp(dash / es + .5, 0., 1.), .3, smoothstep(3., 9., es));
    float mid = line(x, 0., .075, ex) * on * step(.01, dot(uCentre, vec3(1.)));
    c = mix(c, col, paint * .85); c = mix(c, uCentre, mid);
    if (uBand.x > .5) {
      float b = abs(x - uBand.y) / 1.55; float past = smoothstep(uBand.z + 1., uBand.z - 1., s); float eb = ex / 1.55;
      float in0 = clamp((1. - b) / eb + .5, 0., 1.); float rim = smoothstep(.74, .94, b);
      float f = fract((s + b * 1.4) / 14.); float ef = max(es / 14., .001);
      float arrow = smoothstep(0., ef, f) * smoothstep(.16 + ef, .16, f) * smoothstep(.86, .74, b) * smoothstep(.35, .06, ef);
      own = (uCol * (.62 + .5 * rim) + vec3(1.1) * arrow * .8) * in0 * (1. - past); c *= 1. - in0 * (1. - past) * .85;
    }
  } else {
    float roof = smoothstep(uSize.z - ez, uSize.z + ez, z);
    float seam = 1. - .35 * line(mod(s, 6.), 3., .035, es) * (1. - smoothstep(.5, 2., es));
    vec3 panel = vec3(.40, .415, .42) * (.90 + .2 * n2) * seam * (.72 + .28 * smoothstep(0., 1.1, z));
    float n3 = texture(uNoise, vec2(s, z + x) * .43).r;
    vec3 rock = vec3(.100, .098, .096) * (.62 + .5 * n + .35 * n3) * (.8 + .4 * n2);
    c = mix(panel, rock, roof); c *= 1. - .6 * line(z, uSize.z, .06, ez);
    // The lamps, and small lights along the wall.
    float lamp = roof * line(x, 0., .20, ex) * mix(line(q, 0., 1.1, es), .16, smoothstep(5., 14., es)); own += vec3(1., .94, .80) * lamp * 7.;
    float r = mod(s, 21.) - 10.5; own += vec3(1., .42, .05) * line(r, 0., .10, es) * line(z, .85, .06, ez) * 1.6 * (1. - smoothstep(.6, 2.5, es));
  }
  c = c * l * 1.25 + own;
  // Daylight comes in from the end, and further off it is lost in the dust.
  float out0 = max(uExit - s, 0.); c += uDay * (road ? .30 : .22) * exp(-out0 / 17.);
  float d = length(vP - uEye); float f = 1. - exp(-pow(d / 190., 1.3));
  o = done(mix(c, dust + uDay * .32 * exp(-out0 / 32.) * step(uExit, 1e8), f), 1.);
}
"""

    const val VEIL_V = HEAD + "layout(location=0) in vec2 aPos; void main() { gl_Position = vec4(aPos, 0., 1.); }\n"
    const val VEIL_F = HEAD + "uniform vec4 uCol; out vec4 o; void main() { o = uCol; }\n"
}
