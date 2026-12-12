// Отражения в жидкостях. Один шейдер, два прохода за кадр:
//   1) пол (Layer.floor+0.5, u_unitI > 0): отражения юнитов. Всё, что стоит на воде, потом перекрывает их само,
//      а ночная тьма карты ложится поверх, как на обычный пол (неосвещённый юнит и в отражении тёмный);
//   2) свет (Layer.light+1, после тьмы, u_emI/u_glowI > 0): пули, эффекты и блики. Ночью они не гаснут —
//      отражённый свет остаётся светом. Здесь u_texture — силуэты юнитов над жидкостью (несдвинутые):
//      они закрывают отражённый свет, раз проход идёт поверх всего мира (постройки закрывает маска).
//      Силуэты чёрные, а канал r — маска «неба» (высоко висящий свет: капсулы, их факелы, искры в шлейфе).
//      Её берём в точке-источнике: то, что светит высоко, общим сдвигом не отражаем — иначе вода
//      светилась бы прямо под летящей капсулой.
//
// Источники:
//   u_texture  — проход 1: сдвинутые спрайты юнитов этого кадра; проход 2: их силуэты (премультипл. альфа);
//   u_emissive — пули и эффекты ЭТОГО кадра (буфер PostFx к слою света уже заполнен);
//   u_glow     — свечение (bloom) прошлого кадра, вытянутое по вертикали — блики на воде.
// Всё отражённое сдвинуто вниз на один и тот же u_shift — отражение пули вылетает из отражения ствола.
// Буферы сняты своей камерой (u_emCam / u_prevCam) — пересчёт через мировые координаты.
//
// Высоко висящее (летящие капсулы, снаряды навесом) кладёт свой «зеркальный» спрайт уже в отражённой точке (по высоте):
// в проходе 1 — цветом в u_texture, в проходе 2 — светом в канал g буфера силуэтов (цвет u_mirrorCol).
//
// Маска (1 тексель = 1 тайл, линейная фильтрация → мягкий берег): rgb = оттенок·сила отражения, a = рябь.
#define HIGHP
uniform sampler2D u_texture;
uniform sampler2D u_emissive;
uniform sampler2D u_glow;
uniform sampler2D u_mask;
uniform vec2 u_cam;
uniform vec2 u_size;
uniform vec2 u_emCam;
uniform vec2 u_emSize;
uniform vec2 u_prevCam;
uniform vec2 u_prevSize;
uniform vec2 u_tiles;
uniform float u_time;
uniform float u_ripple;
uniform float u_strength;
uniform float u_unitI;
uniform float u_occl;
uniform float u_sky;
uniform float u_emI;
uniform float u_glowI;
uniform float u_shift;
uniform float u_glowStep;
uniform vec3 u_mirrorCol;
varying vec2 v_uv;

float inside(vec2 uv){
    vec2 s = step(vec2(0.0), uv) * step(uv, vec2(1.0));
    return s.x * s.y;
}

// маска «неба» в точке-источнике (мировые координаты → uv кадра), только в проходе света
float sky(vec2 w){
    vec2 uv = (w - u_cam) / u_size + 0.5;
    return smoothstep(0.0, 0.5, texture2D(u_texture, uv).r) * inside(uv) * u_sky;
}

void main(){
    vec2 world = u_cam + (v_uv - 0.5) * u_size;
    vec4 m = texture2D(u_mask, (world / 8.0 + 0.5) / u_tiles);
    float k = max(m.r, max(m.g, m.b));
    if(k < 0.004){
        gl_FragColor = vec4(0.0);
        return;
    }
    vec3 tint = m.rgb / k;

    // рябь: в основном горизонтальное дрожание, зависящее от y (полосы волн), плюс медленный дрейф по x.
    // Амплитуда в мировых единицах; у шлака/воды больше, у вязкой нефти меньше (m.a)
    float t = u_time;
    float amp = u_ripple * (0.3 + m.a);
    vec2 d = vec2(
        sin(world.y * 0.55 + t * 2.3 + sin(world.x * 0.07 + t * 0.6) * 2.0) * 1.2
            + sin(world.y * 1.37 - t * 3.1 + world.x * 0.05) * 0.55,
        sin(world.x * 0.19 + world.y * 0.11 - t * 1.7) * 0.5
    ) * amp;

    // юниты (проход 1): заменяют цвет воды (отражение тёмного корпуса тоже тёмное), а не прибавляются
    vec4 unit = texture2D(u_texture, v_uv + d / u_size) * u_unitI;

    // пули и эффекты: прибавляются
    vec2 eu = (world + vec2(d.x, u_shift + d.y) - u_emCam) / u_emSize + 0.5;
    vec3 em = texture2D(u_emissive, eu).rgb * inside(eu) * u_emI;
    em *= 1.0 - sky(world + vec2(d.x, u_shift + d.y));

    // свечение: 5 выборок вдоль вертикали — вытянутый «столб» блика, как от фонаря на воде
    vec3 g = vec3(0.0);
    for(int i = 0; i < 5; i++){
        float fi = float(i);
        vec2 gw = world + vec2(d.x * 2.0, u_shift + (fi - 1.0) * u_glowStep + d.y);
        vec2 gu = (gw - u_prevCam) / u_prevSize + 0.5;
        g += texture2D(u_glow, gu).rgb * inside(gu) * (1.0 - fi * 0.17) * (1.0 - sky(gw));
    }
    g *= u_glowI / 3.3;

    // проход 2: свет зеркальных спрайтов (канал g, уже в отражённой точке — рябью сдвигаем как юнитов)
    vec3 ml = u_mirrorCol * texture2D(u_texture, v_uv + d / u_size).g * u_sky;

    // проход 2: юнит, стоящий на воде, закрывает отражённый в ней свет
    float occ = texture2D(u_texture, v_uv).a * u_occl;

    float s = k * u_strength;
    vec3 col = (unit.rgb + (em + g + ml) * (1.0 - occ)) * tint * s;
    gl_FragColor = vec4(col, min(unit.a * s, 1.0));
}
