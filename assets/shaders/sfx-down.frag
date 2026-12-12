// Уменьшение вдвое с размытием (dual Kawase): центр ×4 + 4 диагонали.
#define HIGHP
uniform sampler2D u_texture;
uniform vec2 u_texel;
varying vec2 v_uv;

void main(){
    vec2 o = u_texel;
    vec3 s = texture2D(u_texture, v_uv).rgb * 4.0;
    s += texture2D(u_texture, v_uv + vec2(-o.x, -o.y)).rgb;
    s += texture2D(u_texture, v_uv + vec2( o.x, -o.y)).rgb;
    s += texture2D(u_texture, v_uv + vec2(-o.x,  o.y)).rgb;
    s += texture2D(u_texture, v_uv + vec2( o.x,  o.y)).rgb;
    gl_FragColor = vec4(s * 0.125, 1.0);
}
