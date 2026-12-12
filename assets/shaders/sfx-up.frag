// Увеличение вдвое с размытием (dual Kawase, 8 выборок «палаткой»).
// Рисуется с аддитивным смешиванием поверх уровня выше: так уровни пирамиды складываются в одно свечение.
#define HIGHP
uniform sampler2D u_texture;
uniform vec2 u_texel;
varying vec2 v_uv;

void main(){
    vec2 o = u_texel;
    vec3 s = texture2D(u_texture, v_uv + vec2(-o.x * 2.0, 0.0)).rgb;
    s += texture2D(u_texture, v_uv + vec2( o.x * 2.0, 0.0)).rgb;
    s += texture2D(u_texture, v_uv + vec2(0.0, -o.y * 2.0)).rgb;
    s += texture2D(u_texture, v_uv + vec2(0.0,  o.y * 2.0)).rgb;
    s += texture2D(u_texture, v_uv + vec2(-o.x, -o.y)).rgb * 2.0;
    s += texture2D(u_texture, v_uv + vec2( o.x, -o.y)).rgb * 2.0;
    s += texture2D(u_texture, v_uv + vec2(-o.x,  o.y)).rgb * 2.0;
    s += texture2D(u_texture, v_uv + vec2( o.x,  o.y)).rgb * 2.0;
    gl_FragColor = vec4(s / 12.0, 1.0);
}
