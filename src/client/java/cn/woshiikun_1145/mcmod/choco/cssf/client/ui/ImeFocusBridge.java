package cn.woshiikun_1145.mcmod.choco.cssf.client.ui;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;

/**
 * 【作用】输入法（IME）桥接组件：本框架的自绘输入框（{@link ModernTextField}）不是原版
 *         EditBox，也不注册进原版 Screen 的焦点体系——IMBlocker 等输入法管理模组只认
 *         "原版文本组件获得焦点"，识别不到自绘输入框的编辑态，会持续禁用系统输入法，
 *         表现为输入框内按键直出英文、无法切换中英文（原版聊天框正常，问题仅出现在本框架界面）。
 *         本组件持有一个隐藏的原版 TextFieldWidget 作为"焦点替身"：任一 ModernTextField
 *         持有焦点时，把它设为宿主 Screen 的原版焦点元素（替身默认 visible=true 但不加入
 *         Screen children，不参与渲染/导航/叙述，视觉上不可见，同时满足 isActive 判定），
 *         输入法管理模组随即启用输入法，中英文切换恢复正常；焦点释放时清空 Screen 焦点
 *         （恢复禁用）。替身上屏字符由 ModernTextField 的 charTyped 路由正常接收，替身自身
 *         不接收任何编辑事件（零尺寸且不在 children 中）。
 * 【被谁使用】MatchMenuScreen（init 创建，render 每帧同步）。仅客户端。
 */
@Environment(EnvType.CLIENT)
public final class ImeFocusBridge {

    /** 原版输入框焦点替身（零尺寸，不加入 Screen children，仅作 IME 管理模组的识别载体） */
    private final TextFieldWidget widget;

    /*
    此方法用于创建输入法桥接组件（隐藏原版输入框焦点替身）
    调用方：cn.woshiikun_1145.mcmod.choco.cssf.client.screen.MatchMenuScreen 中的 init 方法
    参数：textRenderer 文字渲染器（原版 TextFieldWidget 构造必需）
    返回值：无
    */
    public ImeFocusBridge(TextRenderer textRenderer) {
        this.widget = new TextFieldWidget(textRenderer, 0, 0, 0, 0, Text.empty());
    }

    /*
    此方法用于同步原版焦点：任一自绘输入框持有焦点时聚焦替身组件（触发输入法管理模组启用
    输入法），焦点释放时清空（恢复禁用）。内部带状态变更守卫，每帧调用无重复开销。
    调用方：cn.woshiikun_1145.mcmod.choco.cssf.client.screen.MatchMenuScreen 中的 render 方法
    参数：screen 宿主界面（本替身所属的 Screen）
    返回值：无
    */
    public void sync(Screen screen) {
        // 宿主为空时不同步（screen 在 init 与 render 之间理论上不为 null，NPE 防御）
        if (screen == null) return;
        boolean fieldFocused = ModernTextField.getFocused() != null;
        if (fieldFocused) {
            if (screen.getFocused() != this.widget) {
                screen.setFocused(this.widget);
            }
        } else if (screen.getFocused() == this.widget) {
            screen.setFocused(null);
        }
    }
}
