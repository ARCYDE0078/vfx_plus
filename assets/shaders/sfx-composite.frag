// Итог: преломление под щитами и ударные волны взрывов (сдвиг выборки) → сцена + свечение → экспозиция → контраст → насыщенность →
// сплит-тонинг (холодные индиго-тени, тёплый свет, как в референсе) → виньетка → лёгкий дизеринг.
#define HIGHP
uniform sampler2D u_texture;   // сцена
uniform sampler2D u_bloom;     // свечение (уровень 0 пирамиды после сложения)
uniform sampler2D u_stars;     // лучи-звёзды (при выключенных u_starI = 0)
uniform sampler2D u_haze;      // марево над плавильнями: rg = 0.5 + сдвиг (при u_hazeScale = 0 не читается)
uniform vec2 u_hazeScale;
uniform float u_bloomI;
uniform float u_starI;
uniform float u_exposure;
uniform float u_contrast;
uniform float u_saturation;
uniform float u_toning;
uniform float u_vignette;
uniform vec2 u_aspect;
uniform vec3 u_shadow;
uniform vec3 u_highlight;
uniform vec4 u_wave0;          // ударные волны взрывов реакторов: xy — центр (uv), z — радиус, w — сила (доли высоты экрана)
uniform vec4 u_wave1;          // сила 0 — волны нет, отрицательная — тянет внутрь (схлопывание)
uniform vec4 u_wave2;
uniform vec4 u_wave3;
uniform vec4 u_waveW;          // ширина фронта четырёх волн
uniform vec4 u_flash;          // вспышка на весь экран: rgb — цвет, a — сила
uniform int u_shN;             // силовые купола в кадре (ShieldFx)
uniform vec4 u_sh[12];         // xy — центр (uv), z — радиус (доли высоты), w — сила линзы
uniform vec4 u_shP[12];        // x — поворот (рад), y — граней, z — перегрузка 0..1
uniform vec3 u_shC[12];        // цвет команды
uniform int u_ripN;            // круги от попаданий: они же слегка гнут картинку
uniform vec4 u_rip[6];         // xy — центр, z — радиус кольца, w — сдвиг (доли высоты)
uniform float u_ripW;          // ширина кольца
uniform vec4 u_world;          // xy — левый нижний угол камеры по модулю 500, zw — размер камеры в единицах мира
uniform float u_time;
uniform float u_glint;         // яркость бликов на куполах: ночью приглушена
varying vec2 v_uv;

// Купол как стеклянная линза: всё под ним чуть увеличено, у кромки изгиб сильнее, на самой кромке сдвига нет
// (ванильный контур щита остаётся на месте). Из пересекающихся куполов берётся тот, в чьей середине пиксель глубже.
void lens(inout vec2 off, inout vec3 glass){
    float best = 1.0;
    vec4 sh = vec4(0.0), par = vec4(0.0);
    vec3 col = vec3(0.0);
    vec2 dir = vec2(0.0);
    for(int i = 0; i < 12; i++){
        if(i >= u_shN) break;
        vec4 s = u_sh[i];
        vec2 d = (v_uv - s.xy) * u_aspect;
        float len = length(d);
        if(len >= s.z) continue;
        float sector = 6.2831853 / u_shP[i].y;
        float a = mod(atan(d.y, d.x + 0.000001) - u_shP[i].x, sector) - sector * 0.5;
        float n = len * cos(a) / (s.z * cos(sector * 0.5));
        if(n < best){
            best = n;
            sh = s;
            par = u_shP[i];
            col = u_shC[i];
            dir = d / max(len, 0.0001);
        }
    }
    if(best >= 1.0) return;
    float n = best, r = min(sh.z, 0.35), heat = par.z;
    float pull = r * (0.075 * n * (1.0 - n * n) + 0.06 * smoothstep(0.55, 0.86, n) * (1.0 - smoothstep(0.86, 1.0, n)));
    off -= dir / u_aspect * pull * sh.w;

    // лёгкая дрожь воздуха под куполом; перегретый щит дрожит сильнее
    vec2 w = u_world.xy + v_uv * u_world.zw;
    float inner = smoothstep(0.0, 0.25, 1.0 - n);
    off += vec2(sin(w.y * 0.25133 + u_time * 2.1), cos(w.x * 0.20106 + u_time * 1.7))
        / u_world.zw * (0.16 + 0.55 * heat) * inner * sh.w;

    // блики, как от света сквозь стекло: тонкие бегущие прожилки, ближе к кромке ярче
    float c = sin(w.x * 0.12566 + sin(w.y * 0.07540 + u_time * 0.6) * 2.0 + u_time * 0.9)
        + sin(w.y * 0.15080 + sin(w.x * 0.08796 - u_time * 0.5) * 2.0 - u_time * 0.7);
    c = max(0.0, 1.0 - abs(c) * 1.6);
    c = c * c * c;
    float rimGlow = smoothstep(0.7, 1.0, n);
    glass += mix(col, vec3(1.0), 0.45) * (c * (0.045 + 0.1 * n * n) + rimGlow * rimGlow * 0.09) * min(sh.w, 1.5) * u_glint;
}

// круг от попадания: узкий кольцевой сдвиг; сумма нескольких колец ограничена, чтобы картинку не «плавило»
void rings(inout vec2 off){
    vec2 sum = vec2(0.0);
    for(int i = 0; i < 6; i++){
        if(i >= u_ripN) break;
        vec4 p = u_rip[i];
        vec2 d = (v_uv - p.xy) * u_aspect;
        float dist = length(d);
        float x = (dist - p.z) / u_ripW;
        if(x <= -1.0 || x >= 1.0 || dist < 0.0001) continue;
        float k = 1.0 - x * x;
        sum -= d / dist / u_aspect * (p.w * k * k);
    }
    float m = length(sum * u_aspect), lim = u_ripW * 0.3;
    if(m > lim) sum *= lim / m;
    off += sum;
}

// фронт волны берёт картинку из-под себя ближе к центру — мир «вздувается» кольцом; rim — тонкий светлый гребень
void wave(vec4 w, float width, inout vec2 off, inout float rim){
    if(w.w == 0.0) return;
    vec2 d = (v_uv - w.xy) * u_aspect;
    float dist = length(d);
    float x = (dist - w.z) / width;
    if(x <= -1.0 || x >= 1.0 || dist < 0.0001) return;
    float k = 1.0 - x * x;
    k *= k;
    off -= d / dist / u_aspect * (w.w * k * (0.55 + 0.45 * x));
    rim += k * k * min(abs(w.w) * 40.0, 1.0) * smoothstep(-0.1, 0.5, x);
}

void main(){
    vec2 uv = v_uv;
    if(u_hazeScale.x > 0.0){
        uv += (texture2D(u_haze, v_uv).rg - vec2(128.0 / 255.0)) * u_hazeScale;
    }
    vec2 off = vec2(0.0);
    float rim = 0.0;
    wave(u_wave0, u_waveW.x, off, rim);
    wave(u_wave1, u_waveW.y, off, rim);
    wave(u_wave2, u_waveW.z, off, rim);
    wave(u_wave3, u_waveW.w, off, rim);
    vec3 glass = vec3(0.0);
    if(u_shN > 0) lens(off, glass);
    if(u_ripN > 0) rings(off);
    uv += off;
    vec3 c = texture2D(u_texture, uv).rgb;
    if(off.x != 0.0 || off.y != 0.0){
        // на фронте цвета чуть расходятся, как в линзе
        c.r = texture2D(u_texture, uv + off * 0.14).r;
        c.b = texture2D(u_texture, uv - off * 0.14).b;
    }
    // свечение кладём «экраном», а не простым сложением (0.5.5): на тёмном фоне ореол тот же,
    // а уже светлое (постройки, юниты, вспышки лечения во всю постройку) не выбеливается —
    // чем светлее пиксель, тем меньше к нему добавляется
    vec3 b = texture2D(u_bloom, uv).rgb * u_bloomI + texture2D(u_stars, uv).rgb * u_starI;
    c += b * (1.0 - c);

    c = clamp(c * u_exposure, 0.0, 1.0);
    c = clamp((c - 0.5) * u_contrast + 0.5, 0.0, 1.0);

    float l = dot(c, vec3(0.2126, 0.7152, 0.0722));
    c = clamp(mix(vec3(l), c, u_saturation), 0.0, 1.0);

    vec3 tint = mix(u_shadow, u_highlight, smoothstep(0.05, 0.8, l));
    c *= mix(vec3(1.0), tint, u_toning);

    // гребни волн и вспышка — тоже «экраном», белое не выбеливается дальше
    c += vec3(1.0, 0.96, 0.92) * min(rim * 0.2, 0.35) * (1.0 - c);
    c += u_flash.rgb * u_flash.a * (1.0 - c);
    c += min(glass, vec3(0.4)) * (1.0 - c);

    // r = 0 в центре, 1 в углах (с учётом пропорций экрана — круг, а не овал)
    vec2 d = (v_uv - 0.5) * u_aspect;
    float r = length(d) / length(0.5 * u_aspect);
    c *= 1.0 - u_vignette * smoothstep(0.3, 1.0, r);

    // ±0.5/255: убирает полосы на плавных градиентах свечения и виньетки
    float n = fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453);
    c += (n - 0.5) / 255.0;

    gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
}
