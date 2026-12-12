#define HIGHP
// Тени, шаг 2: один проход «развёртки» к солнцу по карте высот (проходов 3–4, см. Shadows.sweep).
// R — высота, до которой точка закрыта: берём лучшее из себя и трёх точек в сторону солнца, вычитая, на сколько луч
// успел подняться (xy — сдвиг, z — подъём). Шаг растёт вчетверо от прохода к проходу — вместе это весь луч подряд,
// без пропусков: пропуски и давали «лесенку». G (пустота) и B (своя высота) переносятся как есть.

uniform sampler2D u_height;
uniform vec3 u_a;
uniform vec3 u_b;
uniform vec3 u_c;
varying vec2 v_uv;

void main(){
    vec4 c = texture2D(u_height, v_uv);
    float s = max(c.r, texture2D(u_height, v_uv + u_a.xy).r - u_a.z);
    s = max(s, texture2D(u_height, v_uv + u_b.xy).r - u_b.z);
    s = max(s, texture2D(u_height, v_uv + u_c.xy).r - u_c.z);
    gl_FragColor = vec4(s, c.g, c.b, 1.0);
}
