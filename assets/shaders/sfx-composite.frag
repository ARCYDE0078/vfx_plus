// Итог: сцена + свечение → экспозиция → контраст → насыщенность →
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
varying vec2 v_uv;

void main(){
    vec2 uv = v_uv;
    if(u_hazeScale.x > 0.0){
        uv += (texture2D(u_haze, v_uv).rg - vec2(128.0 / 255.0)) * u_hazeScale;
    }
    vec3 c = texture2D(u_texture, uv).rgb;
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

    // r = 0 в центре, 1 в углах (с учётом пропорций экрана — круг, а не овал)
    vec2 d = (v_uv - 0.5) * u_aspect;
    float r = length(d) / length(0.5 * u_aspect);
    c *= 1.0 - u_vignette * smoothstep(0.3, 1.0, r);

    // ±0.5/255: убирает полосы на плавных градиентах свечения и виньетки
    float n = fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453);
    c += (n - 0.5) / 255.0;

    gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
}
