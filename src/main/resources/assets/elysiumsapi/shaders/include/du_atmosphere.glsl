// ElysiumAPI P3-2 atmosphere LUTs — shared medium model, LUT parameterizations and phase
// functions. Implemented from published technique (no third-party code):
//  - LUT structure + multi-scatter closed form: Hillaire, "A Scalable and Production Ready Sky
//    and Atmosphere Rendering Technique", EGSR 2020
//  - transmittance parameterization: Bruneton & Neyret, "Precomputed Atmospheric Scattering", 2008
//  - Rayleigh/Mie/ozone coefficients: Bruneton via Hillaire (RGB point samples at 680/550/440 nm)
//
// Conventions: distances in KILOMETRES, planet-centric frame with +y up through the camera.
// The sun's illuminance at the top of the atmosphere is 1 (white); consumers apply exposure.

layout(std140) uniform DUAtmo {
    vec4 uRayleigh;   // xyz scattering /km, w scale height Hr (km)
    vec4 uMie;        // x scattering /km, y absorption /km, z scale height Hm (km), w phase g
    vec4 uOzone;      // xyz absorption /km, w layer-center altitude (km)
    vec4 uRadii;      // x ground radius Rg, y atmosphere top Rt, z camera radius, w ozone half-width
    vec4 uAtmoSun;    // xyz sun direction (world, y up), w exposure
    vec4 uAp;         // aerial perspective: x max distance (km), y km per world block (art-directed
                      // distance exaggeration — real MC scale shows ~no haze), zw unused
};

const float DU_PI = 3.14159265358979;

// Nearest forward intersection distance of the ray (radius r, direction cosine mu vs up) with the
// sphere of radius R around the planet center; -1.0 = no forward hit.
float du_raySphere(float r, float mu, float R) {
    float b = r * mu;
    float c = r * r - R * R;
    float disc = b * b - c;
    if (disc < 0.0) {
        return -1.0;
    }
    float s = sqrt(disc);
    float t0 = -b - s;
    float t1 = -b + s;
    return t0 >= 0.0 ? t0 : (t1 >= 0.0 ? t1 : -1.0);
}

// Medium at altitude h km above ground: Rayleigh + Mie scattering separately (they carry
// different phase functions) and total extinction (adds Mie absorption and the ozone layer,
// which absorbs and never scatters — it is what colors sunsets).
void du_media(float h, out vec3 scatR, out float scatM, out vec3 ext) {
    float dR = exp(-h / uRayleigh.w);
    float dM = exp(-h / uMie.z);
    float dO = max(0.0, 1.0 - abs(h - uOzone.w) / uRadii.w);
    scatR = uRayleigh.xyz * dR;
    scatM = uMie.x * dM;
    ext = scatR + vec3(scatM + uMie.y * dM) + uOzone.xyz * dO;
}

// Bruneton mapping for the transmittance LUT: (r, mu) <-> uv over the domain of rays that do NOT
// hit the ground. x runs distance-to-top between its min (straight up) and max (horizon-grazing),
// y is the normalized horizon distance rho — both chosen so the horizon lands on texel edges.
vec2 du_transUv(float r, float mu) {
    float Rg = uRadii.x;
    float Rt = uRadii.y;
    float H = sqrt(max(1.0e-6, Rt * Rt - Rg * Rg));
    float rho = sqrt(max(0.0, r * r - Rg * Rg));
    float d = du_raySphere(r, mu, Rt);
    float dMin = Rt - r;
    float dMax = rho + H;
    return vec2(clamp((d - dMin) / (dMax - dMin), 0.0, 1.0), rho / H);
}

void du_transRMu(vec2 uv, out float r, out float mu) {
    float Rg = uRadii.x;
    float Rt = uRadii.y;
    float H = sqrt(max(1.0e-6, Rt * Rt - Rg * Rg));
    float rho = H * uv.y;
    r = sqrt(rho * rho + Rg * Rg);
    float dMin = Rt - r;
    float dMax = rho + H;
    float d = dMin + uv.x * (dMax - dMin);
    mu = d <= 0.0 ? 1.0 : (H * H - rho * rho - d * d) / (2.0 * r * d);
    mu = clamp(mu, -1.0, 1.0);
}

// Sun transmittance at (r, muSun) with the planet's own shadow: zero when the ray to the sun
// passes through the ground (the LUT's domain excludes those rays).
vec3 du_sunTransmittance(sampler2D transLut, float r, float muSun) {
    if (du_raySphere(r, muSun, uRadii.x) >= 0.0) {
        return vec3(0.0);
    }
    return texture(transLut, du_transUv(r, muSun)).rgb;
}

// Multi-scatter LUT mapping: x = sun zenith cosine (-1..1), y = altitude (0..Rt-Rg).
vec2 du_msUv(float h, float muSun) {
    return vec2(muSun * 0.5 + 0.5, clamp(h / (uRadii.y - uRadii.x), 0.0, 1.0));
}

float du_phaseRayleigh(float c) {
    return 3.0 / (16.0 * DU_PI) * (1.0 + c * c);
}

// Cornette-Shanks Mie phase.
float du_phaseMie(float c, float g) {
    float g2 = g * g;
    return 3.0 / (8.0 * DU_PI) * ((1.0 - g2) * (1.0 + c * c))
            / ((2.0 + g2) * pow(1.0 + g2 - 2.0 * g * c, 1.5));
}

// Sky-view LUT latitude warp (Hillaire): pins the horizon to the v=0.5 row and concentrates
// texels there. l = elevation angle in [-pi/2, pi/2].
float du_skyViewV(float l) {
    return 0.5 + 0.5 * sign(l) * sqrt(abs(l) / (DU_PI * 0.5));
}

float du_skyViewL(float v) {
    float s = 2.0 * v - 1.0;
    return sign(s) * s * s * (DU_PI * 0.5);
}

// Aerial-perspective slice mapping (KEEP the two directions in sync): squared distribution
// concentrates slices near the camera, where terrain actually is. slice01 in [0,1] over the
// atlas's 32 tiles; tile s integrates the ray over [0, du_apDist((s+1)/32)].
float du_apDist(float slice01) {
    return slice01 * slice01 * uAp.x;
}

float du_apSlice01(float tKm) {
    return sqrt(clamp(tKm / uAp.x, 0.0, 1.0));
}
