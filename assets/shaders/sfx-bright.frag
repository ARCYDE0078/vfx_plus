// Яркий проход: что будет светиться. Два источника:
//  1) пули и эффекты (u_emissive) — светятся почти целиком, как ванильный bloom;
//  2) вся сцена (u_texture), но только то, что ярче порога, — лампы, лава, вспышки,
//     освещённые светом карты места. Порог с мягким «коленом», чтобы край свечения не рвался.
// Заодно уменьшаем картинку в 2 (или 4) раза: 4 билинейные выборки = усреднение 4×4 пикселей.
#define HIGHP
uniform sampler2D u_texture;
uniform sampler2D u_emissive;
uniform vec2 u_texel;
uniform float u_threshold;
uniform float u_sceneGain;
uniform float u_emThreshold;
uniform float u_emGain;
uniform float u_scale;
varying vec2 v_uv;

// доля цвета выше порога t (мягкое колено шириной 2*knee); l — по чему меряем яркость
float excess(vec3 c, float l, float t){
    float knee = 0.1;
    float soft = clamp(l - t + knee, 0.0, 2.0 * knee);
    soft = soft * soft / (4.0 * knee + 0.0001);
    return max(soft, l - t) / max(l, 0.0001);
}

void main(){
    vec2 a = vec2(-u_texel.x, -u_texel.y), b = vec2(u_texel.x, -u_texel.y);
    vec3 sc = (texture2D(u_texture, v_uv + a).rgb + texture2D(u_texture, v_uv - a).rgb
             + texture2D(u_texture, v_uv + b).rgb + texture2D(u_texture, v_uv - b).rgb) * 0.25;
    // эмиссия хранится premultiplied (буфер очищали прозрачным) — rgb уже умножен на альфу
    vec3 em = (texture2D(u_emissive, v_uv + a).rgb + texture2D(u_emissive, v_uv - a).rgb
             + texture2D(u_emissive, v_uv + b).rgb + texture2D(u_emissive, v_uv - b).rgb) * 0.25;

    // сцену меряем по светлоте (luminance): светлый песок/соль/снег днём не должны светиться,
    // а пули/эффекты — по самому яркому каналу, чтобы насыщенно-красная пуля светилась как белая.
    // Порог эффектов ~0.5: серый дым взрывов (0.6–0.8 × альфа) почти не светится, яркие пули и вспышки — да
    float ls = dot(sc, vec3(0.2126, 0.7152, 0.0722));
    float le = max(em.r, max(em.g, em.b));
    vec3 glow = sc * excess(sc, ls, u_threshold) * u_sceneGain + em * excess(em, le, u_emThreshold) * u_emGain;
    // u_scale = 1/число уровней: при сложении уровней пирамиды 8-битный буфер не упрётся в потолок
    gl_FragColor = vec4(glow * u_scale, 1.0);
}
