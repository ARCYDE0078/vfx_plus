#define HIGHP
// Свет с тенями. Для каждого пикселя идём к источнику по полю расстояний до заслонов (стены, крупные постройки):
// чем ближе луч прошёл к заслону по сравнению с «шириной» источника — тем глубже тень, поэтому край мягкий и
// расширяется с расстоянием от заслона. Плюс «фаски»: стороны блока, открытые к свету, светлее, от света — темнее.

uniform sampler2D u_circle;  // ванильный круг света — незатенённый свет выглядит как в игре
uniform sampler2D u_sdf;     // r * 80 - 16 — расстояние до заслона (мировых единиц); gb — открытая сторона внутреннего угла
uniform sampler2D u_relief;  // по тайлу: открыта ли сторона слева, справа, снизу, сверху
uniform vec4 u_region;       // круг в атласе
uniform vec2 u_size;         // размер поля расстояний в мире
uniform vec2 u_tiles;        // он же в тайлах
uniform float u_steps;
uniform float u_bevel;
uniform float u_flash;       // 0 — в буфер света игры, 1 — в буфер вспышек

varying vec4 v_color;
varying vec4 v_light;
varying vec2 v_params;
varying vec2 v_pos;

float dist(vec2 p){
    return texture2D(u_sdf, p / u_size).r * 80.0 - 16.0;
}

void main(){
    vec2 off = v_pos - v_light.xy;
    float r = v_light.z;
    float d = length(off);
    if(d >= r) discard;
    vec2 dir = d > 0.001 ? -off / d : vec2(0.0);

    //сколько света пришло бы без заслонов; там, где почти ничего, дальше не считаем
    vec4 base;
    if(u_flash > 0.5){
        float q = d * d / (r * r);
        base = vec4(v_color.rgb, v_color.a * (1.0 - q) * (1.0 - q));
    }else{
        vec4 tex = texture2D(u_circle, mix(u_region.xy, u_region.zw, off / r * 0.5 + 0.5));
        base = vec4(v_color.rgb * tex.rgb, v_color.a * tex.a);
    }
    if(base.a < 0.004) discard;

    float vis = 1.0;
    float end = d - v_light.w;
    if(v_params.y > 0.0 && end > 0.0){
        float t = 0.0;
        //внутренний угол «лесенки», свет с открытой стороны: идём не из самого угла, а чуть отступив от него
        vec2 nook = (texture2D(u_sdf, v_pos / u_size).gb - 128.0 / 255.0) * 2.0;
        vec2 from = v_pos + nook * 3.0 * clamp(dot(nook, dir) * 2.0 + 0.3, 0.0, 1.0);
        float here = dist(from);
        //пиксель на самом заслоне (крыша): своя глыба его не заслоняет — идём к свету, пока не отойдём от неё
        //на 6 ед. (это глубже выемок «лесенки» по краю скалы); чем глубже в сплошной скале, тем темнее
        if(here < 0.0){
            float depth = 0.0;
            bool out_ = false;
            for(int i = 0; i < 24; i++){
                if(t >= end) break;
                float h = dist(from + dir * t);
                if(h > 6.0){ out_ = true; break; }
                if(h < 0.0) depth = t;
                t += max(abs(h), 1.5);
            }
            vis = 1.0 - 0.8 * smoothstep(14.0, 44.0, depth);
            if(!out_) t = end;
        }
        float start = t;
        bool touching = here >= 0.0; //пиксель вплотную у стены с освещённой стороны — это ещё не тень
        for(int i = 0; i < 40; i++){
            if(float(i) >= u_steps || t >= end) break;
            float h = dist(from + dir * t);
            if(touching){
                if(h > -1.0 && h <= 1.0){ t += 1.5; continue; }
                touching = false;
            }
            //полуширина полутени: растёт от заслона к свету, но у самого источника сужается
            float w = max(min(v_params.x * (t - start) / max(d - start, 1.0), 0.5 * (d - t)), 0.8);
            vis = min(vis, clamp(0.5 + h / (2.0 * w), 0.0, 1.0));
            if(vis <= 0.0) break;
            t += clamp(h, 2.0, 40.0);
        }
    }
    float seen = 1.0 - v_params.y * (1.0 - vis);

    float lit = 0.0;
    float shade = 0.0;
    if(u_bevel > 0.0){
        vec2 cell = floor(v_pos / 8.0);
        vec4 side = texture2D(u_relief, (cell + 0.5) / u_tiles);
        vec2 lp = v_pos / 8.0 - cell - 0.5;
        vec4 e = smoothstep(vec4(0.08), vec4(0.5), vec4(-lp.x, lp.x, -lp.y, lp.y)) * side;
        float f = dot(vec2(e.y - e.x, e.w - e.z), dir);
        lit = max(f, 0.0) * u_bevel;
        shade = max(-f, 0.0) * u_bevel;
    }

    if(u_flash > 0.5){
        float k = base.a * seen * (1.0 + lit * 0.9) * max(1.0 - shade * 0.7, 0.0);
        gl_FragColor = vec4(base.rgb * k, base.a * shade);
    }else{
        float a = base.a * seen * (1.0 + lit * 1.4) * max(1.0 - shade * 0.7, 0.0);
        gl_FragColor = vec4(base.rgb, clamp(a, 0.0, 1.0));
    }
}
