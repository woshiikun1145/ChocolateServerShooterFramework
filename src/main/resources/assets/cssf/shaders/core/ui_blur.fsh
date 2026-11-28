#version 150

// 【作用】毛玻璃（高斯近似模糊）片段着色器：以 gl_FragCoord 反算屏幕 UV，
//         对主画面纹理（Sampler0，绘制前由 CssfUi 复制的 framebuffer 副本）
//         做 13 采样两轴 + 斜向模糊，权重归一。模糊半径由 uBlurRadius 控制。
// 【被谁使用】assets/cssf/shaders/core/ui_blur.json 的 fragment 段（cssf:ui_blur 程序）。

uniform sampler2D Sampler0;
uniform vec2 uScreenSize;
uniform vec2 uTexelSize;
uniform float uBlurRadius;

out vec4 fragColor;

void main() {
    vec2 uv = gl_FragCoord.xy / uScreenSize;
    float r = uBlurRadius;

    vec4 sum = texture(Sampler0, uv) * 0.16;
    // 轴向 1.5 / 3.5 双环 + 斜向 1.2 环，权重合计 1.0
    sum += texture(Sampler0, uv + vec2(uTexelSize.x * 1.5 * r, 0.0)) * 0.10;
    sum += texture(Sampler0, uv - vec2(uTexelSize.x * 1.5 * r, 0.0)) * 0.10;
    sum += texture(Sampler0, uv + vec2(0.0, uTexelSize.y * 1.5 * r)) * 0.10;
    sum += texture(Sampler0, uv - vec2(0.0, uTexelSize.y * 1.5 * r)) * 0.10;
    sum += texture(Sampler0, uv + vec2(uTexelSize.x * 1.2 * r, uTexelSize.y * 1.2 * r)) * 0.06;
    sum += texture(Sampler0, uv + vec2(-uTexelSize.x * 1.2 * r, uTexelSize.y * 1.2 * r)) * 0.06;
    sum += texture(Sampler0, uv + vec2(uTexelSize.x * 1.2 * r, -uTexelSize.y * 1.2 * r)) * 0.06;
    sum += texture(Sampler0, uv + vec2(-uTexelSize.x * 1.2 * r, -uTexelSize.y * 1.2 * r)) * 0.06;
    sum += texture(Sampler0, uv + vec2(uTexelSize.x * 3.5 * r, 0.0)) * 0.05;
    sum += texture(Sampler0, uv - vec2(uTexelSize.x * 3.5 * r, 0.0)) * 0.05;
    sum += texture(Sampler0, uv + vec2(0.0, uTexelSize.y * 3.5 * r)) * 0.05;
    sum += texture(Sampler0, uv - vec2(0.0, uTexelSize.y * 3.5 * r)) * 0.05;

    // 目标 alpha 强制为 1：Iris/Sodium 环境下世界内容的帧缓冲 alpha≈0，透传采样 alpha
    // 会在 SRC_ALPHA 混合下令整个模糊层不可见（表现为"模糊不起作用"）；
    // 背景模糊语义上是不透明背景替换，原版环境 alpha 本就≈1，行为不变
    fragColor = vec4(sum.rgb, 1.0);
}
