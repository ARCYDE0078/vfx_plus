#define HIGHP
// Тени, шаг 3: точка в тени, если заслон (R) проходит выше её собственной высоты (B). Поэтому блок не затеняет сам
// себя, а на низкое рядом тень ложится. G — пустота (космос): там теней нет.
// Две выборки по трети текселя поперёк луча сглаживают «пилу» на косых краях.

uniform sampler2D u_sweep;
uniform vec2 u_origin;
uniform vec2 u_scale;
uniform vec2 u_tap;
uniform float u_soft;
uniform float u_alpha;
varying vec2 v_uv;

float shade(vec2 p){
    vec4 c = texture2D(u_sweep, p);
    return smoothstep(0.0, u_soft, c.r - c.b) * (1.0 - c.g);
}

void main(){
    vec2 p = u_origin + v_uv * u_scale;
    float a = (shade(p - u_tap) + shade(p + u_tap)) * 0.5 * u_alpha;
    //чуть синее чёрного — как тень под открытым небом
    gl_FragColor = vec4(0.01, 0.01, 0.04, a);
}
