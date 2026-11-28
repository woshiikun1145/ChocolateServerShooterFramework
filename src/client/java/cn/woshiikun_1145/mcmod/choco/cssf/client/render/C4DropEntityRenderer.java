package cn.woshiikun_1145.mcmod.choco.cssf.client.render;

import cn.woshiikun_1145.mcmod.choco.cssf.bomb.C4DropEntity;
import cn.woshiikun_1145.mcmod.choco.cssf.item.ModItems;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.render.OverlayTexture;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.entity.EntityRenderer;
import net.minecraft.client.render.entity.EntityRendererFactory;
import net.minecraft.client.render.item.ItemRenderer;
import net.minecraft.client.render.model.json.ModelTransformationMode;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.item.ItemStack;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.RotationAxis;

/**
 * 【作用】C4 掉落实体渲染器（cssf:item_c4）：渲染 cssf:c4 物品的 GUI/地面模型，
 *         随存活时间缓慢自转 + 上下悬浮（原版掉落物观感），缩放 0.5。
 * 【被谁使用】CssfClient（EntityRendererRegistry 注册 cssf:item_c4 → 本类）。仅客户端。
 */
@Environment(EnvType.CLIENT)
public class C4DropEntityRenderer extends EntityRenderer<C4DropEntity> {

    private final ItemRenderer itemRenderer;
    private final ItemStack stack = new ItemStack(ModItems.C4);

    public C4DropEntityRenderer(EntityRendererFactory.Context ctx) {
        super(ctx);
        this.itemRenderer = ctx.getItemRenderer();
    }

    /**
     * 【作用】渲染掉落的 C4：上移 0.3（悬浮在碰撞盒内目视居中）→ Y 轴缓慢自转 →
     *         缩放 0.5 → FIXED 模式渲染 cssf:c4 物品模型。
     * 参数：entity 掉落实体；yaw 朝向（未使用）；tickDelta 帧间插值；matrices 矩阵栈；
     *       vertexConsumers 顶点消费者；light 光照值
     * 返回值：无
     */
    @Override
    public void render(C4DropEntity entity, float yaw, float tickDelta, MatrixStack matrices,
                       VertexConsumerProvider vertexConsumers, int light) {
        matrices.push();
        // 上下悬浮：原版掉落物同款 sin 波动（周期约 2.5 秒，幅度 0.1）
        float hover = MathHelper.sin((entity.age + tickDelta) * 0.1f) * 0.05f + 0.05f;
        matrices.translate(0.0, 0.3 + hover, 0.0);
        matrices.multiply(RotationAxis.POSITIVE_Y.rotationDegrees((entity.age + tickDelta) * 1.5f));
        matrices.scale(0.5f, 0.5f, 0.5f);
        this.itemRenderer.renderItem(stack, ModelTransformationMode.FIXED, false,
                matrices, vertexConsumers, light, OverlayTexture.DEFAULT_UV,
                this.itemRenderer.getModel(stack, entity.getWorld(), null, 0));
        matrices.pop();
    }

    @Override
    public Identifier getTexture(C4DropEntity entity) {
        // 物品模型渲染走方块图集（getTexture 仅由 super.render 通道要求实现）
        return Identifier.ofVanilla("textures/atlas/blocks.png");
    }
}
