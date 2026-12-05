package cn.woshiikun_1145.mcmod.choco.cssf.client.ui;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import org.lwjgl.glfw.GLFW;

import java.util.function.Consumer;

/**
 * 【作用】自绘现代化文本输入框（立即渲染）：圆角底色 + 聚焦主题色描边 + 占位提示 +
 *         光标闪烁 + 选区高亮；渲染全部经 CssfUi 立即管线（drawRoundedRect/drawTextImmediate）
 *         直接写入 framebuffer，与 DrawContext 批处理提交时序完全解耦，结构上不可能穿透。
 *         编辑能力自实现：插入/退格/删除、左右方向键、Home/End、选区（Shift+方向键/Shift+点击/
 *         Ctrl+A）、剪贴板（Ctrl+C/X/V）、中文 IME（charTyped 接收输入法上屏字符）。
 * 焦点模型：静态唯一焦点（{@link #focused}），同一时刻至多一个输入框持有焦点；点击框内聚焦，
 *         点击框外由宿主 Screen（MatchMenuScreen#mouseClicked）统一取消焦点。
 * 渲染模型：面板在绘制流程中仅调用 setBounds/setVisible 记录几何与可见性（含滚出可视区的隐藏），
 *         实际绘制由宿主在内容 scissor 关闭并 context.draw() 全量提交批处理内容后调
 *         render() 统一执行——输入框物理压在面板底色之上（与下拉选项浮层同机制）。
 * 【被谁使用】ClanTabPanel（搜索/创建编辑对话框 5 个）、PersonalizeTabPanel（主题 HEX/头像账号）、
 *           SettingsTabPanel（音量/线程数值）、MatchTabPanel（预设命名）。ConfigScreen 不使用本控件。
 */
@Environment(EnvType.CLIENT)
public class ModernTextField {

    /** 全局唯一焦点输入框（跨面板共享，保证同一时刻至多一个输入框处于编辑态） */
    private static ModernTextField focused;

    /** 获取当前持有焦点的输入框（无则 null）。 */
    public static ModernTextField getFocused() {
        return focused;
    }

    /** 取消全部焦点（切标签页/关闭对话框时由宿主调用）。 */
    public static void clearFocus() {
        focused = null;
    }

    private final String hint;
    private String text = "";
    private int maxLength = 32;
    private Consumer<String> changedListener;
    /** 输入字符过滤器（null = 不过滤；对键入与粘贴统一生效，程序化 setText 不过滤） */
    private java.util.function.Predicate<Character> inputFilter;

    // 几何（GUI 坐标，每帧由面板写入；渲染经宿主浮层执行）
    private int x;
    private int y;
    private int w;
    private int h = 16;
    private boolean visible = false;

    // 编辑状态：光标与选区锚点为字符下标（selAnchor == cursor 表示无选区）；
    // firstChar 为可见窗口起始下标（长文本水平滚动，规避整串测宽）
    private int cursor;
    private int selAnchor;
    private int firstChar;
    private int viewEnd;
    private TextRenderer font;

    /*
    此方法用于创建自绘文本输入框
    调用方：各面板的 initWidgets/makeField
    参数：hint 空内容且未聚焦时显示的占位提示
    返回值：无
    */
    public ModernTextField(String hint) {
        this.hint = hint;
    }

    // ==================== 配置与状态 ====================

    /** 设置最大字符数上限（超长输入在插入时截断）。 */
    public void setMaxLength(int maxLength) {
        this.maxLength = maxLength;
    }

    /**
     * 设置输入字符过滤器（null = 不过滤）：对键入与粘贴统一生效，被过滤的字符直接丢弃
     * （如 HEX 输入框限定 0-9/a-f/A-F）。程序化 setText 不过滤（面板回显合法值）。
     * 参数：filter 字符过滤器谓词
     * 返回值：无
     */
    public void setInputFilter(java.util.function.Predicate<Character> filter) {
        this.inputFilter = filter;
    }

    /** 设置文本变化监听（插入/删除/粘贴等任何文本变更时回调，与 vanilla 行为一致 setText 也触发）。 */
    public void setChangedListener(Consumer<String> changedListener) {
        this.changedListener = changedListener;
    }

    /** 获取当前文本。 */
    public String getText() {
        return text;
    }

    /**
     * 设置文本（光标/选区钳制到合法区间，可见窗口同步收缩；文本变化时触发监听）。
     */
    public void setText(String s) {
        if (s == null) s = "";
        if (s.length() > maxLength) s = s.substring(0, maxLength);
        boolean changed = !s.equals(text);
        text = s;
        cursor = Math.min(cursor, text.length());
        selAnchor = Math.min(selAnchor, cursor);
        clampWindow();
        if (changed && changedListener != null) changedListener.accept(text);
    }

    /** 可见窗口下标钳制到当前文本区间内（清空/删减文本后陈旧窗口不得残留，防止 charIndexAt 越界）。 */
    private void clampWindow() {
        if (firstChar > text.length()) firstChar = text.length();
        if (viewEnd > text.length()) viewEnd = text.length();
    }

    /** 设置几何矩形（GUI 坐标，由面板绘制流程每帧写入）。 */
    public void setBounds(int x, int y, int w, int h) {
        this.x = x;
        this.y = y;
        this.w = w;
        this.h = h;
    }

    /** 设置本帧可见性（面板绘制流程写入；渲染经宿主浮层统一执行，不可见时不绘制也不响应点击）。 */
    public void setVisible(boolean visible) {
        this.visible = visible;
    }

    /** 是否持有焦点。 */
    public boolean isFocused() {
        return focused == this;
    }

    /** 设置焦点（true = 抢占全局焦点；false = 仅在自身持有时取消）。 */
    public void setFocused(boolean f) {
        if (f) {
            if (focused != null && focused != this) focused.selAnchor = focused.cursor;
            focused = this;
        } else if (focused == this) {
            focused = null;
        }
    }

    /** 鼠标坐标是否在本输入框内（宿主"点击外部取消焦点"判定用）。 */
    public boolean contains(double mx, double my) {
        return ModernUi.inRect(mx, my, x, y, w, h);
    }

    // ==================== 渲染 ====================

    /**
     * 绘制输入框（宿主浮层调用）：底色/描边 → 选区高亮 → 文字（或占位提示）→ 光标闪烁。
     * 全部经立即管线物理落屏，调用顺序即落屏顺序。
     * 参数：context 绘制上下文；tr 文字渲染器；mouseX/mouseY 鼠标位置（悬停反馈）
     * 返回值：无
     */
    public void render(DrawContext context, TextRenderer tr, int mouseX, int mouseY) {
        if (!visible) return;
        this.font = tr;
        boolean focused = isFocused();
        boolean hovered = ModernUi.inRect(mouseX, mouseY, x, y, w, h);

        // 底色与描边：聚焦主题色描边，常态弱边，悬停微亮
        CssfUi.drawRoundedRect(x, y, x + w, y + h, 3,
                hovered && !focused ? ModernUi.CARD_BG_HOVER : ModernUi.CARD_BG,
                focused ? ModernUi.accent() : ModernUi.CARD_BORDER,
                focused ? 1f : 0.5f);

        if (text.isEmpty() && !focused) {
            CssfUi.drawTextImmediate(tr, hint, x + 4, y + (h - 8) / 2f, ModernUi.TEXT_FADED, false);
            return;
        }

        updateWindow(tr);
        // 选区高亮（可见窗口交集）
        int a = Math.min(selAnchor, cursor);
        int b = Math.max(selAnchor, cursor);
        if (a != b) {
            int s = Math.max(a, firstChar);
            int e = Math.min(b, viewEnd);
            if (s < e) {
                int sx = x + 4 + widthBetween(tr, firstChar, s);
                int ex = x + 4 + widthBetween(tr, firstChar, e);
                CssfUi.drawRoundedRect(sx, y + 2, ex, y + h - 2, 0,
                        ModernUi.withAlpha(ModernUi.accent(), 0.35f), 0, 0f);
            }
        }

        // 文本（可见窗口切片）
        if (viewEnd > firstChar) {
            CssfUi.drawTextImmediate(tr, text.substring(firstChar, viewEnd),
                    x + 4, y + (h - 8) / 2f, ModernUi.TEXT_PRIMARY, false);
        }

        // 光标（聚焦时 500ms 周期闪烁，宽度 1px）
        if (focused && System.currentTimeMillis() / 500 % 2 == 0) {
            int cx = x + 4 + widthBetween(tr, firstChar, cursor);
            CssfUi.drawRoundedRect(cx, y + 3, cx + 1, y + h - 3, 0, ModernUi.accent(), 0, 0f);
        }
    }

    /**
     * 维护可见窗口 [firstChar, viewEnd)：保证光标可见；窗口右界按字符宽累计推进。
     * 每步只增减一个字符宽（单字符 substring 测宽），长文本（如 base64 徽标）不产生整串测宽开销。
     * 参数：tr 文字渲染器
     * 返回值：无
     */
    private void updateWindow(TextRenderer tr) {
        int maxTextW = Math.max(1, w - 8);
        if (firstChar > text.length()) firstChar = text.length();
        if (cursor < firstChar) firstChar = cursor;
        int caretW = widthBetween(tr, firstChar, cursor);
        while (caretW > maxTextW && firstChar < cursor) {
            caretW -= charWidth(tr, text.charAt(firstChar));
            firstChar++;
        }
        viewEnd = firstChar;
        int acc = 0;
        while (viewEnd < text.length() && acc + charWidth(tr, text.charAt(viewEnd)) <= maxTextW) {
            acc += charWidth(tr, text.charAt(viewEnd));
            viewEnd++;
        }
    }

    /** 单字符像素宽度（yarn 1.21.1 无单字符测宽 API，经单字符 substring 测宽）。 */
    private static int charWidth(TextRenderer tr, char c) {
        return tr.getWidth(String.valueOf(c));
    }

    /** 区间 [from, to) 的像素宽度（窗口内子串，长度有界）。 */
    private int widthBetween(TextRenderer tr, int from, int to) {
        if (from >= to) return 0;
        return tr.getWidth(text.substring(Math.max(0, from), Math.min(text.length(), to)));
    }

    // ==================== 输入 ====================

    /**
     * 鼠标点击：点框内 → 聚焦并按点击位置定位光标（Shift+点击扩展选区）；点框外不消费。
     * 参数：mouseX/mouseY 鼠标坐标；button 鼠标键
     * 返回值：true = 点击在本框内且已消费
     */
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (!visible || button != 0 || !contains(mouseX, mouseY)) return false;
        setFocused(true);
        int idx = charIndexAt(mouseX);
        if (Screen.hasShiftDown()) {
            cursor = idx;
        } else {
            cursor = idx;
            selAnchor = idx;
        }
        return true;
    }

    /** 由点击 X 反推可见窗口内的字符下标（半字符宽度以内归前一字，越过末端 = 窗口末尾；
     *  全程按当前文本长度钳制，窗口陈旧时不得越界）。 */
    private int charIndexAt(double mouseX) {
        if (text.isEmpty()) return 0;
        int rel = (int) Math.floor(mouseX - x - 4);
        int acc = 0;
        int end = Math.min(viewEnd, text.length());
        for (int i = firstChar; i < end; i++) {
            int cw = charWidth(font, text.charAt(i));
            if (rel < acc + cw / 2f) return i;
            acc += cw;
        }
        return end;
    }

    /**
     * 键盘按键：仅持有焦点时处理（编辑/导航/剪贴板），其余按键不消费交回宿主。
     * 与原版 EditBox 对齐：焦点时吞掉一切可打印字符键（含中文 IME 组合期间的字母键）——
     * 否则组合中的字母会泄漏到原版 KeyBinding（移动/打开聊天等），打断输入法组合，
     * 表现为输入框内无法正常用中文输入法打字。ESC/TAB/F1~F12/回车等功能键仍交回宿主
     * （界面关闭、对话框、子导航切换不受影响）。
     * 参数：keyCode GLFW 键码；scanCode 扫描码；modifiers 修饰键位掩码
     * 返回值：true = 本框已消费该按键
     */
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (!isFocused()) return false;
        boolean shift = (modifiers & GLFW.GLFW_MOD_SHIFT) != 0;
        boolean ctrl = (modifiers & GLFW.GLFW_MOD_CONTROL) != 0;
        int a = Math.min(selAnchor, cursor);
        int b = Math.max(selAnchor, cursor);
        boolean hasSel = a != b;
        switch (keyCode) {
            case GLFW.GLFW_KEY_A -> {
                if (ctrl) {
                    selAnchor = 0;
                    cursor = text.length();
                    return true;
                }
                return false;
            }
            case GLFW.GLFW_KEY_C -> {
                if (ctrl && hasSel) {
                    MinecraftClient.getInstance().keyboard.setClipboard(text.substring(a, b));
                }
                return ctrl;
            }
            case GLFW.GLFW_KEY_X -> {
                if (ctrl) {
                    if (hasSel) {
                        MinecraftClient.getInstance().keyboard.setClipboard(text.substring(a, b));
                        deleteSelection();
                    }
                    return true;
                }
                return false;
            }
            case GLFW.GLFW_KEY_V -> {
                if (ctrl) {
                    insert(MinecraftClient.getInstance().keyboard.getClipboard());
                    return true;
                }
                return false;
            }
            case GLFW.GLFW_KEY_BACKSPACE -> {
                if (hasSel) {
                    deleteSelection();
                } else if (cursor > 0) {
                    // 先记位再删除：deleteRange 内部会把越界光标钳回新文本长度，
                    // 若直接 moveCursor(cursor - 1) 会双重减一（光标异常左跳一格）
                    int pos = cursor;
                    deleteRange(pos - 1, pos);
                    moveCursor(pos - 1, false);
                }
                return true;
            }
            case GLFW.GLFW_KEY_DELETE -> {
                if (hasSel) {
                    deleteSelection();
                } else if (cursor < text.length()) {
                    deleteRange(cursor, cursor + 1);
                }
                return true;
            }
            case GLFW.GLFW_KEY_LEFT -> {
                moveCursor(hasSel && !shift ? a : Math.max(0, cursor - 1), shift);
                return true;
            }
            case GLFW.GLFW_KEY_RIGHT -> {
                moveCursor(hasSel && !shift ? b : Math.min(text.length(), cursor + 1), shift);
                return true;
            }
            case GLFW.GLFW_KEY_HOME -> {
                moveCursor(0, shift);
                return true;
            }
            case GLFW.GLFW_KEY_END -> {
                moveCursor(text.length(), shift);
                return true;
            }
            default -> {
                // 吞掉可打印字符键（SPACE~WORLD_2 覆盖字母/数字/标点，KP 区为小键盘等价键）：
                // 防止中文 IME 组合期间的字母键触发原版 KeyBinding；功能键交回宿主
                boolean printable = (keyCode >= GLFW.GLFW_KEY_SPACE && keyCode <= GLFW.GLFW_KEY_WORLD_2)
                        || (keyCode >= GLFW.GLFW_KEY_KP_0 && keyCode <= GLFW.GLFW_KEY_KP_EQUAL);
                return printable;
            }
        }
    }

    /**
     * 输入字符（含中文 IME 上屏）：仅持有焦点时插入；控制字符与按住 Ctrl 时的字符不消费
     * （Ctrl 组合由 keyPressed 处理，避免 Ctrl+V 把字母 v 插进文本）。
     * 参数：chr 输入字符；modifiers 修饰键位掩码
     * 返回值：true = 本框已消费该字符
     */
    public boolean charTyped(char chr, int modifiers) {
        if (!isFocused()) return false;
        if (chr < 32 || chr == 127) return false;
        if ((modifiers & GLFW.GLFW_MOD_CONTROL) != 0) return false;
        insert(String.valueOf(chr));
        return true;
    }

    // ==================== 文本编辑内核 ====================

    /** 在光标处插入文本（替换既有选区；先按输入过滤器剔除非法字符，再按 maxLength 截断）后触发监听。 */
    private void insert(String s) {
        if (s == null || s.isEmpty()) return;
        // 输入过滤器：键入与粘贴统一剔除非法字符（如 HEX 输入框限定十六进制）
        if (inputFilter != null) {
            StringBuilder filtered = new StringBuilder();
            for (char c : s.toCharArray()) {
                if (inputFilter.test(c)) filtered.append(c);
            }
            s = filtered.toString();
        }
        if (s.isEmpty()) return;
        int a = Math.min(selAnchor, cursor);
        StringBuilder sb = new StringBuilder(text);
        sb.replace(a, Math.max(selAnchor, cursor), "");
        int room = maxLength - sb.length();
        if (room <= 0) return;
        if (s.length() > room) s = s.substring(0, room);
        sb.insert(a, s);
        text = sb.toString();
        cursor = a + s.length();
        selAnchor = cursor;
        clampWindow();
        if (changedListener != null) changedListener.accept(text);
    }

    /** 删除当前选区，光标落在选区起点。 */
    private void deleteSelection() {
        deleteRange(Math.min(selAnchor, cursor), Math.max(selAnchor, cursor));
        moveCursor(Math.min(selAnchor, cursor), false);
    }

    /** 删除 [from, to) 区间字符并触发监听。 */
    private void deleteRange(int from, int to) {
        if (from >= to) return;
        text = new StringBuilder(text).replace(from, to, "").toString();
        if (cursor > text.length()) cursor = text.length();
        if (selAnchor > text.length()) selAnchor = text.length();
        clampWindow();
        if (changedListener != null) changedListener.accept(text);
    }

    /** 移动光标；非扩展模式同时折叠选区到光标处。 */
    private void moveCursor(int target, boolean extend) {
        target = Math.max(0, Math.min(text.length(), target));
        cursor = target;
        if (!extend) selAnchor = cursor;
    }
}
