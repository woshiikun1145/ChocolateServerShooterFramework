#version 150

// 【作用】CSSF 现代 GUI 通用顶点着色器（毛玻璃/圆角矩形共用）：
//         仅传递顶点位置（POSITION 格式），由 ProjMat（GUI 正交投影）变换到裁剪空间。
// 【被谁使用】assets/cssf/shaders/core/ui_blur.json 与 ui_rounded.json 的 vertex 段引用。

in vec4 Position;

uniform mat4 ModelViewMat;
uniform mat4 ProjMat;

void main() {
    gl_Position = ProjMat * ModelViewMat * Position;
}
