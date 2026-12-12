// Источник лучей-звёзд: только КОМПАКТНЫЕ яркие точки (вспышки, ядра пуль).
// Уровень пирамиды минус более размытый уровень = «высокие частоты»: у большого
// ровного пятна (лава, широкий взрыв) они почти нулевые, и звезда-крест на полэкрана не рисуется.
#define HIGHP
uniform sampler2D u_texture;   // уровень N
uniform sampler2D u_blurred;   // уровень N+1 (вдвое меньше и размытее)
uniform float u_unscale;       // снять масштаб 1/уровней, заложенный в ярком проходе
uniform float u_threshold;
uniform float u_highpass;
varying vec2 v_uv;

void main(){
    vec3 c = texture2D(u_texture, v_uv).rgb;
    vec3 b = texture2D(u_blurred, v_uv).rgb;
    vec3 p = max((c - b * u_highpass) * u_unscale - vec3(u_threshold), 0.0);
    gl_FragColor = vec4(p, 1.0);
}
