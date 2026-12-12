#define HIGHP
// Тени юнитов: маска силуэтов (R) кладётся на мир с мягким краем — центр и восемь выборок по кругу.
// Там, где уже лежит тень постройки (u_shade, те же данные, что в sfx-shadowmix.frag), сила меньше: u_shaded.

uniform sampler2D u_mask;
uniform sampler2D u_shade;
uniform vec2 u_origin;
uniform vec2 u_scale;
uniform vec2 u_blur;
uniform float u_alpha;
uniform float u_shaded;
uniform vec2 u_shadeOrigin;
uniform vec2 u_shadeScale;
uniform float u_soft;
varying vec2 v_uv;

float at(vec2 p, float x, float y){
    return texture2D(u_mask, p + vec2(x, y) * u_blur).r;
}

void main(){
    vec2 p = u_origin + v_uv * u_scale;
    float a = at(p, 0.0, 0.0) * 0.2
        + (at(p, 1.0, 0.0) + at(p, -1.0, 0.0) + at(p, 0.0, 1.0) + at(p, 0.0, -1.0)) * 0.12
        + (at(p, 0.7, 0.7) + at(p, -0.7, 0.7) + at(p, 0.7, -0.7) + at(p, -0.7, -0.7)) * 0.08;
    if(a < 0.004) discard;
    vec4 c = texture2D(u_shade, u_shadeOrigin + v_uv * u_shadeScale);
    float shade = u_shaded < u_alpha ? smoothstep(0.0, u_soft, c.r - c.b) * (1.0 - c.g) : 0.0;
    gl_FragColor = vec4(0.01, 0.01, 0.04, a * mix(u_alpha, u_shaded, shade));
}
