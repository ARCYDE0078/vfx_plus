// Луч в одну ось (в обе стороны), проход Кавасе: 7 выборок с шагом 4^проход.
// Три прохода подряд (шаг 1, 4, 16) дают непрерывный луч длиной до 63 текселей с затуханием decay^расстояние.
#define HIGHP
uniform sampler2D u_texture;
uniform vec2 u_step;      // шаг выборки в uv: направление / размер буфера * 4^проход
uniform float u_falloff;  // decay^(4^проход) — вес следующей выборки этого прохода
uniform float u_gain;
varying vec2 v_uv;

void main(){
    vec3 sum = texture2D(u_texture, v_uv).rgb;
    float w = 1.0;
    for(int i = 1; i <= 3; i++){
        w *= u_falloff;
        vec2 d = u_step * float(i);
        sum += (texture2D(u_texture, v_uv + d).rgb + texture2D(u_texture, v_uv - d).rgb) * w;
    }
    gl_FragColor = vec4(sum * u_gain, 1.0);
}
