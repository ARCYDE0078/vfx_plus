// Квад одного источника света (все источники кадра — одним мешем). Позиции — от начала поля расстояний.
attribute vec4 a_position;
attribute vec4 a_color;
attribute vec4 a_light;   // xy — источник, z — радиус, w — «мёртвая зона» у источника (его же блок не заслоняет)
attribute vec2 a_params;  // x — размер источника (мягкость тени), y — сила тени

uniform mat4 u_proj;
uniform vec2 u_origin;

varying vec4 v_color;
varying vec4 v_light;
varying vec2 v_params;
varying vec2 v_pos;

void main(){
    v_color = a_color;
    //цвет упакован в float: младший бит альфы теряется
    v_color.a *= 255.0 / 254.0;
    v_light = a_light;
    v_params = a_params;
    v_pos = a_position.xy;
    gl_Position = u_proj * vec4(a_position.xy + u_origin, 0.0, 1.0);
}
