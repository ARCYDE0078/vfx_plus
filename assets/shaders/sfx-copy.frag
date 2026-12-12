// Просто перенос текстуры: возвращаем захваченные пули/эффекты обратно в кадр.
#define HIGHP
uniform sampler2D u_texture;
varying vec2 v_uv;

void main(){
    gl_FragColor = texture2D(u_texture, v_uv);
}
