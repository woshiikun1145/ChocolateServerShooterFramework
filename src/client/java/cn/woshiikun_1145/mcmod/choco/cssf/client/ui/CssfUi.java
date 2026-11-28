package cn.woshiikun_1145.mcmod.choco.cssf.client.ui;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.render.GameRenderer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.rendering.v1.CoreShaderRegistrationCallback;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gl.Framebuffer;
import net.minecraft.client.gl.GlUniform;
import net.minecraft.client.gl.ShaderProgram;
import net.minecraft.client.render.BufferBuilder;
import net.minecraft.client.render.BufferRenderer;
import net.minecraft.client.render.Tessellator;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.VertexFormat;
import net.minecraft.client.render.VertexFormats;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.Identifier;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL30;

/**
 * 【作用】CSSF 现代 GUI 底层绘制器：注册两个自定义 core shader（cssf:ui_blur 模糊采样、
 *         cssf:ui_rounded SDF 圆角矩形），提供全屏背景模糊与圆角矩形（可带描边）绘制方法。
 *         模糊实现（三步管线，与 Iris 光影兼容）：①捕获背景——世界渲染结束的时点
 *         （GameRendererWorldCaptureMixin 在 GameRenderer.renderWorld TAIL 注入）把主渲染目标
 *         颜色纹理拷贝到临时副本纹理（glCopyTexSubImage2D，规避"绘制目标与采样源同一纹理"
 *         的反馈环；该时点世界画面完整且无任何 GUI 内容，且避开 Iris 在世界与 GUI 之间改绑
 *         帧缓冲/解绑纹理单元的干扰）；②模糊着色——全屏四边形以模糊 shader
 *         按屏幕 UV（gl_FragCoord/uScreenSize）采样副本纹理计算模糊；③合成——模糊结果
 *         即 GUI 背景（显式绑定主 framebuffer 为绘制目标，防 Iris 等改绑），其上层再绘制
 *         按钮文字等 UI 元素（由调用方渲染顺序保证）。
 *         圆角矩形在片段着色器内以 SDF 抗锯齿计算覆盖度，填充/描边颜色由 uniform 传入。
 *         全部绘制接受 GUI 缩放坐标（Screen 渲染坐标），内部按窗口 scale 换算为 fb 像素。
 * 【被谁使用】CssfClient（onInitializeClient 注册 shader）；MatchMenuScreen/ShopScreen/
 *           ModernUi（毛玻璃背景与圆角面板绘制）。
 */
@Environment(EnvType.CLIENT)
public final class CssfUi {

    private static ShaderProgram blurShader;
    private static ShaderProgram roundedShader;

    // 主 framebuffer 的副本纹理（模糊采样源；尺寸随窗口变化重建）
    private static int fbCopyTexture = -1;
    private static int copyWidth = 0;
    private static int copyHeight = 0;

    // 本帧世界画面已捕获标记：由 GameRendererWorldCaptureMixin 在 renderWorld HEAD 复位、
    // TAIL（世界画面完整且无任何 GUI 内容的时点）捕获置位；drawWorldBlur 优先复用该捕获
    private static boolean worldCapturedThisFrame = false;

    /**
     * 【作用】世界帧开始（GameRendererWorldCaptureMixin 在 GameRenderer.renderWorld HEAD 注入）：
     *         复位"本帧已捕获世界画面"标记（世界未渲染时标记保持 false，模糊回退调用时点捕获）。
     * 【被谁使用】GameRendererWorldCaptureMixin（mixin 配置自动应用）。仅客户端。
     * 参数：无
     * 返回值：无
     */
    public static void onWorldFrameBegin() {
        worldCapturedThisFrame = false;
    }

    /**
     * 【作用】世界帧结束（GameRendererWorldCaptureMixin 在 GameRenderer.renderWorld TAIL 注入）：
     *         此刻主渲染目标里是完整的世界画面（世界+手，无任何 GUI 内容），且主帧缓冲刚由
     *         原版/光影管线（Iris 最终 pass 写回后 bindWrite）完成绑定——立即把世界画面捕获到
     *         副本纹理，供 GUI 阶段的背景模糊采样（Iris 兼容：避开世界渲染结束与 GUI 绘制之间
     *         的所有帧缓冲/纹理单元状态变更）。捕获失败仅告警，模糊回退调用时点捕获。
     * 【被谁使用】GameRendererWorldCaptureMixin（mixin 配置自动应用）。仅客户端。
     * 参数：无
     * 返回值：无
     */
    public static void onWorldFrameEnd() {
        try {
            Framebuffer fbo = MinecraftClient.getInstance().getFramebuffer();
            int fbW = fbo.textureWidth;
            int fbH = fbo.textureHeight;
            if (fbW <= 0 || fbH <= 0) return;
            copyFramebufferTexture(fbo, fbW, fbH);
            worldCapturedThisFrame = true;
        } catch (Exception e) {
            worldCapturedThisFrame = false;
            Cssf.LOGGER.warn("[CSSF - CssfUi] Failed to capture world framebuffer for blur", e);
        }
    }

    private CssfUi() {}

    /**
     * 【作用】注册本模组的两个 GUI core shader（由 Fabric CoreShaderRegistrationCallback 加载
     *         assets/cssf/shaders/core/ 下的 json 与 GLSL）。
     * 【被谁使用】CssfClient#onInitializeClient（客户端初始化时调用一次）。
     */
    public static void register() {
        CoreShaderRegistrationCallback.EVENT.register(context -> {
            context.register(Identifier.of("cssf", "ui_blur"), VertexFormats.POSITION,
                    program -> blurShader = program);
            context.register(Identifier.of("cssf", "ui_rounded"), VertexFormats.POSITION,
                    program -> roundedShader = program);
        });
    }

    // ==================== 背景模糊 ====================

    /**
     * 【作用】绘制全屏背景模糊层（三步管线，Iris 光影兼容加固）：
     *         ①捕获——默认复用世界帧捕获（renderWorld TAIL 时点，世界画面完整且无任何 GUI
     *         内容，Iris 兼容）；forceRecapture=true（弹窗场景）强制调用时点重捕当前画面
     *         （含宿主界面）；本帧未捕获时回退到调用时点拷贝；
     *         ②模糊——全屏四边形以模糊 shader 采样副本纹理（屏幕 UV 反算）；
     *         ③合成——模糊结果直接落屏为 GUI 背景，其上层由调用方绘制 UI 元素。
     *         兼容加固：绘制前显式把主 framebuffer 绑定为 GL_DRAW_FRAMEBUFFER 绘制目标
     *         并重绑副本纹理到采样单元（Iris 等会改绑帧缓冲/纹理单元，不显式绑定会
     *         画错目标/采错纹理），完成后恢复。
     * @param radius 模糊半径（fb 像素；3.0 毛玻璃 / 5.5 高斯 / 4.0 均值档）
     * @param forceRecapture true=调用时点强制重捕当前画面（弹窗场景，含宿主界面）
     * 【被谁使用】CssfUi#drawConfiguredBlur（界面背景）/CssfUi#drawScreenBlur（弹窗背景）。
     * 参数：radius 模糊半径（fb 像素）
     * 返回值：无
     */
    private static void drawWorldBlur(float radius, boolean forceRecapture) {
        if (blurShader == null) return;
        MinecraftClient client = MinecraftClient.getInstance();
        Framebuffer fbo = client.getFramebuffer();
        int fbW = fbo.textureWidth;
        int fbH = fbo.textureHeight;
        if (fbW <= 0 || fbH <= 0) return;

        // ---- ① 捕获背景：优先复用世界帧捕获（renderWorld TAIL 时点，世界画面完整且无 GUI，
        //         Iris 兼容）；弹窗等需要"含宿主画面"的场景强制调用时点重捕；
        //         极端场景（无世界帧渲染）回退到调用时点捕获
        if (forceRecapture || !worldCapturedThisFrame) {
            copyFramebufferTexture(fbo, fbW, fbH);
        }

        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableCull();
        // GUI 语义：原版 DrawContext.draw() 提交批处理内容时同样关闭深度测试——
        // 否则在 Iris 光影管线等会重置深度状态的环境下，本全屏四边形可能被世界深度剔除
        RenderSystem.disableDepthTest();
        // 保存绘制目标与采样单元的旧绑定（finally 中恢复）
        int previousDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        try {
            // ---- ③ 合成准备：显式绑定主 framebuffer 为绘制目标（Iris 可能改绑了 DRAW 目标）----
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, fbo.fbo);
            RenderSystem.setShader(() -> blurShader);
            setVec2(blurShader, "uScreenSize", fbW, fbH);
            setVec2(blurShader, "uTexelSize", 1.0f / fbW, 1.0f / fbH);
            setFloat(blurShader, "uBlurRadius", radius);
            // ---- ② 模糊着色前重绑副本纹理到 0 号采样单元（中间步骤可能改绑纹理单元）----
            RenderSystem.activeTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, fbCopyTexture);

            float guiW = client.getWindow().getScaledWidth();
            float guiH = client.getWindow().getScaledHeight();
            drawQuad(0, 0, guiW, guiH);
        } finally {
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, previousDrawFbo);
            RenderSystem.enableDepthTest();
            RenderSystem.enableCull();
        }
    }

    /**
     * 【作用】绘制半透明遮罩全屏层（模糊方式 = mask）：在世界上叠一层半透明灰色，
     *         不做任何模糊采样（无拷贝、无自定义 shader）。立即管线绘制——本方法在界面渲染
     *         最早期调用，批处理化会把遮罩推迟到帧末盖住全部 UI，必须直接写入 framebuffer。
     * 【被谁使用】CssfUi#drawConfiguredBlur（模糊模式 = mask 时调用）。
     * 参数：argb 遮罩颜色（含 alpha）
     * 返回值：无
     */
    public static void drawScreenMask(int argb) {
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableDepthTest();
        try {
            RenderSystem.setShader(GameRenderer::getPositionColorProgram);
            MinecraftClient client = MinecraftClient.getInstance();
            float guiW = client.getWindow().getScaledWidth();
            float guiH = client.getWindow().getScaledHeight();
            Tessellator tessellator = Tessellator.getInstance();
            BufferBuilder buffer = tessellator.begin(VertexFormat.DrawMode.QUADS, VertexFormats.POSITION_COLOR);
            buffer.vertex(0, 0, 0).color(argb);
            buffer.vertex(0, guiH, 0).color(argb);
            buffer.vertex(guiW, guiH, 0).color(argb);
            buffer.vertex(guiW, 0, 0).color(argb);
            BufferRenderer.drawWithGlobalProgram(buffer.end());
        } finally {
            RenderSystem.enableDepthTest();
        }
    }

    /**
     * 【作用】按客户端配置的模糊模式绘制全屏背景（各界面背景统一入口）：
     *         frosted_glass 毛玻璃（radius 3.0，默认）/ gaussian 高斯模糊（radius 5.5，最强）/
     *         box 均值模糊（radius 4.0，中档）/ mask 半透明遮罩（无模糊）/ none 不模糊。
     *         前三种共用同一模糊管线（差异仅半径），配置在设置页"显示"区切换，下一帧渲染即生效。
     *         采样源 = 世界帧捕获（renderWorld TAIL 时点的纯世界画面，Iris 兼容）。
     * 【被谁使用】MatchMenuScreen/ShopScreen/MatchReadyScreen 渲染主入口（界面背景）。
     */
    public static void drawConfiguredBlur() {
        String mode = cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClientConfig.getBlurMode();
        switch (mode) {
            case cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClientConfig.BLUR_NONE -> {
                // 不模糊：跳过绘制
            }
            case cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClientConfig.BLUR_GAUSSIAN -> drawWorldBlur(5.5f, false);
            // 均值模糊：radius 4.0（与高斯共用采样核，半径档位区分强度）
            case cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClientConfig.BLUR_BOX -> drawWorldBlur(4.0f, false);
            // 半透明遮罩：不做模糊，仅叠一层半透明灰色（50% 中灰）
            case cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClientConfig.BLUR_MASK ->
                    drawScreenMask(0x80808080);
            // 默认毛玻璃（含未知值兜底）
            default -> drawWorldBlur(3.0f, false);
        }
    }

    /**
     * 【作用】弹窗背景模糊（PopupNotice 专用）：与 drawConfiguredBlur 同配置，但强制在
     *         调用时点重新捕获当前画面（世界 + 宿主界面已绘制内容）再模糊——弹窗背后是
     *         "模糊的完整菜单"，不透明模糊层物理盖住全部宿主文字/控件，杜绝残留。
     *         模糊模式 = mask/none 时无模糊层，宿主内容仅被弹窗自带遮罩压暗（模式语义）。
     * 【被谁使用】PopupNotice#render（宿主内容绘制完成后调用）。仅客户端。
     * 参数：无
     * 返回值：无
     */
    public static void drawScreenBlur() {
        String mode = cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClientConfig.getBlurMode();
        switch (mode) {
            case cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClientConfig.BLUR_NONE -> {
                // 不模糊：跳过绘制
            }
            case cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClientConfig.BLUR_GAUSSIAN -> drawWorldBlur(5.5f, true);
            case cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClientConfig.BLUR_BOX -> drawWorldBlur(4.0f, true);
            case cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClientConfig.BLUR_MASK ->
                    drawScreenMask(0x80808080);
            default -> drawWorldBlur(3.0f, true);
        }
    }

    /** 拷贝指定 framebuffer 的颜色附件到副本纹理（尺寸变化时重建存储）。 */
    private static void copyFramebufferTexture(Framebuffer fbo, int width, int height) {
        if (fbCopyTexture < 0) {
            fbCopyTexture = GL11.glGenTextures();
        }
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, fbCopyTexture);
        if (copyWidth != width || copyHeight != height) {
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, width, height, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (java.nio.ByteBuffer) null);
            // 采样过滤必须设为 LINEAR：纹理无 mipmaps，默认 MIN_FILTER（NEAREST_MIPMAP_LINEAR）
            // 会导致纹理不完整 → 采样返回纯黑（毛玻璃区域全黑的根因）；钳制包裹防止边缘拖影
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            copyWidth = width;
            copyHeight = height;
        }
        // 副本纹理绑定在 0 号纹理单元（模糊 shader 的 Sampler0 默认采样单元）。
        // 显式绑定主 framebuffer 为 GL_READ_FRAMEBUFFER：glCopyTexSubImage2D 从"当前绑定的
        // 读取帧缓冲"拷贝，Iris 光影管线等环境可能绑定了自己的帧缓冲，不显式绑定会拷错来源
        RenderSystem.activeTexture(GL13.GL_TEXTURE0);
        int previousReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fbo.fbo);
        GL11.glCopyTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, 0, 0, width, height);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, previousReadFbo);
    }

    // ==================== 圆角矩形 ====================

    /**
     * 【作用】绘制圆角矩形（SDF 抗锯齿，支持内描边）。
     * @param x1/y1/x2/y2 矩形对角（GUI 缩放坐标，任意方向）
     * @param radius      圆角半径（GUI 像素）
     * @param fillArgb    填充色 ARGB
     * @param borderArgb  描边色 ARGB（alpha 0 = 不描边）
     * @param borderWidth 描边宽度（GUI 像素，自边缘向内）
     * 【被谁使用】ModernUi.panel/button/card 等高层绘制助手与各界面直接调用。
     */
    public static void drawRoundedRect(float x1, float y1, float x2, float y2,
                                       float radius, int fillArgb, int borderArgb, float borderWidth) {
        if (roundedShader == null) return;
        MinecraftClient client = MinecraftClient.getInstance();
        Framebuffer fbo = client.getFramebuffer();
        int fbW = fbo.textureWidth;
        int fbH = fbo.textureHeight;
        if (fbW <= 0 || fbH <= 0) return;
        float scale = (float) client.getWindow().getScaleFactor();
        if (scale <= 0) return;

        // GUI 坐标（Y 向下）→ fb 像素坐标（Y 向上）：y 翻转换算
        float rx1 = x1 * scale;
        float rx2 = x2 * scale;
        float ry1 = fbH - y2 * scale;
        float ry2 = fbH - y1 * scale;

        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableCull();
        // GUI 语义：关闭深度测试（原版 GUI 批处理提交同款），防止 Iris 光影管线等
        // 重置深度状态后矩形被世界深度剔除而不可见
        RenderSystem.disableDepthTest();
        try {
            RenderSystem.setShader(() -> roundedShader);
            setVec4(roundedShader, "uRect", Math.min(rx1, rx2), Math.min(ry1, ry2),
                    Math.max(rx1, rx2), Math.max(ry1, ry2));
            setFloat(roundedShader, "uRadius", radius * scale);
            setVec4(roundedShader, "uColor",
                    ((fillArgb >> 16) & 0xFF) / 255f,
                    ((fillArgb >> 8) & 0xFF) / 255f,
                    (fillArgb & 0xFF) / 255f,
                    ((fillArgb >>> 24) & 0xFF) / 255f);
            setVec4(roundedShader, "uBorderColor",
                    ((borderArgb >> 16) & 0xFF) / 255f,
                    ((borderArgb >> 8) & 0xFF) / 255f,
                    (borderArgb & 0xFF) / 255f,
                    ((borderArgb >>> 24) & 0xFF) / 255f);
            setFloat(roundedShader, "uBorderWidth", borderWidth * scale);

            // 四边形略微外扩 2 GUI 像素，覆盖抗锯齿过渡带
            float pad = 2f;
            drawQuad(Math.min(x1, x2) - pad, Math.min(y1, y2) - pad,
                    Math.max(x1, x2) + pad, Math.max(y1, y2) + pad);
        } finally {
            RenderSystem.enableDepthTest();
            RenderSystem.enableCull();
        }
    }

    /** 以全局 shader 程序绘制一个四边形（GUI 坐标）。 */
    private static void drawQuad(float x1, float y1, float x2, float y2) {
        Tessellator tessellator = Tessellator.getInstance();
        BufferBuilder buffer = tessellator.begin(VertexFormat.DrawMode.QUADS, VertexFormats.POSITION);
        buffer.vertex(x1, y1, 0);
        buffer.vertex(x1, y2, 0);
        buffer.vertex(x2, y2, 0);
        buffer.vertex(x2, y1, 0);
        BufferRenderer.drawWithGlobalProgram(buffer.end());
    }

    // ==================== 立即模式文字 ====================

    /** 立即提交文字的顶点提供器与矩阵栈（渲染线程专用，静态复用避免每次绘制分配） */
    private static final VertexConsumerProvider.Immediate immediateText =
            VertexConsumerProvider.immediate(new net.minecraft.client.util.BufferAllocator(2048));
    private static final MatrixStack textMatrices = new MatrixStack();

    /**
     * 【作用】以立即模式绘制文字：字形顶点经独立 Immediate 提供器在本次调用内直接提交进
     *         framebuffer（不经过 DrawContext 批处理管线，与任何提交时序无关）。
     *         绘制期间关闭深度测试（与原版 GUI 提交语义一致，防止被世界深度剔除）。
     *         用于需要"写入即定层"的场景（如下拉选项浮层的标签），与 drawRoundedRect
     *         组合可实现矩形与文字的严格物理落屏顺序。
     * 【被谁使用】ProfileTabPanel/SettingsTabPanel 的 drawDropdownOverlay（下拉选项浮层文字）。
     * 参数：tr 文字渲染器；text 文本内容；x/y GUI 缩放坐标（文字左上角）；
     *       color ARGB 颜色；shadow 是否绘制阴影
     * 返回值：无
     */
    public static void drawTextImmediate(TextRenderer tr, String text, float x, float y, int color, boolean shadow) {
        if (text == null || text.isEmpty()) return;
        RenderSystem.disableDepthTest();
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        try {
            textMatrices.push();
            textMatrices.translate(x, y, 0);
            tr.draw(text, 0, 0, color, shadow, textMatrices.peek().getPositionMatrix(),
                    immediateText, TextRenderer.TextLayerType.NORMAL, 0, 15728880);
            immediateText.draw();
        } finally {
            textMatrices.pop();
            RenderSystem.enableDepthTest();
        }
    }

    // ==================== uniform 工具（uniform 未声明时静默跳过） ====================

    private static void setFloat(ShaderProgram program, String name, float value) {
        GlUniform uniform = program.getUniform(name);
        if (uniform != null) uniform.set(value);
    }

    private static void setVec2(ShaderProgram program, String name, float x, float y) {
        GlUniform uniform = program.getUniform(name);
        if (uniform != null) uniform.set(x, y);
    }

    private static void setVec4(ShaderProgram program, String name,
                                float x, float y, float z, float w) {
        GlUniform uniform = program.getUniform(name);
        if (uniform != null) uniform.set(x, y, z, w);
    }

    static {
        Cssf.LOGGER.debug("[CSSF - CssfUi] UI renderer loaded");
    }
}
