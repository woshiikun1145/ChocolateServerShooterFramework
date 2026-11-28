#version 150

// 【作用】圆角矩形片段着色器（SDF 抗锯齿）：以 gl_FragCoord 对 uRect 定义的
//         矩形做圆角盒距离场计算，输出填充色与（可选）内描边色。
//         坐标均为 framebuffer 像素（Y 轴向上，调用方负责 GUI 坐标翻转换算）。
// 【被谁使用】assets/cssf/shaders/core/ui_rounded.json 的 fragment 段（cssf:ui_rounded 程序）。

uniform vec4 uRect;        // x1, y1, x2, y2（fb 像素，y1 < y2，Y 向上）
uniform vec2 uScreenSize;
uniform float uRadius;
uniform vec4 uColor;       // 填充色（straight alpha）
uniform vec4 uBorderColor; // 描边色；alpha <= 0 时关闭描边
uniform float uBorderWidth;// 描边宽度（fb 像素，自边缘向内）

out vec4 fragColor;

// 有符号距离：圆角盒（iq SDF）
float sdRoundedBox(vec2 p, vec2 b, float r) {
    vec2 q = abs(p) - b + r;
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

void main() {
    vec2 pos = gl_FragCoord.xy;
    vec2 center = vec2((uRect.x + uRect.z) * 0.5, (uRect.y + uRect.w) * 0.5);
    vec2 halfSize = vec2(abs(uRect.z - uRect.x) * 0.5, abs(uRect.w - uRect.y) * 0.5);
    float radius = min(uRadius, min(halfSize.x, halfSize.y));
    float d = sdRoundedBox(pos - center, halfSize, radius);

    // 1px 抗锯齿带
    float fill = 1.0 - smoothstep(-1.0, 1.0, d);
    float border = 0.0;
    if (uBorderWidth > 0.0 && uBorderColor.a > 0.0) {
        border = 1.0 - smoothstep(-1.0, 1.0, abs(d + uBorderWidth * 0.5) - uBorderWidth * 0.5);
    }

    vec4 col = uColor * fill;
    col = mix(col, uBorderColor, border);
    fragColor = vec4(col.rgb, col.a);
}
