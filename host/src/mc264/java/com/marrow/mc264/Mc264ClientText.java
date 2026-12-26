package com.marrow.mc264;

import com.marrow.hostcore.HostQueryCodec;
import com.marrow.hostcore.PlayerOpsCodec;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.util.StringDecomposer;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemLore;

/** Client-only {@link HostQueryCodec.Handler} that returns client text as style runs (op 44). */
final class Mc264ClientText implements HostQueryCodec.Handler {
    /** Sources matching {@code packages/sdk/client_text.blood}. */
    static final int SOURCE_MESSAGE = 0;
    static final int SOURCE_SIDEBAR = 1;
    static final int SOURCE_TAB_ENTRY = 2;
    static final int SOURCE_TAB_TEXT = 3;
    static final int SOURCE_SCREEN_TITLE = 4;
    static final int SOURCE_MENU_SLOT = 5;
    static final int SOURCE_INVENTORY_SLOT = 6;
    static final int SOURCE_ENTITY = 7;
    static final int SOURCE_ACCOUNT = 8;

    static final int REQ_BYTES = 16;
    /** Matches {@code CLIENT_MESSAGE_RING_CAP} in {@code packages/sdk/services_v2.blood}. */
    static final int MESSAGE_CAP = 256;
    private static final Component NEW_LINE = Component.literal("\n");

    private record Message(long seq, Component text) {}

    private final Mc264Adapter adapter;
    private final Mc264PlayerTab playerTab;
    private final ArrayDeque<Message> messages = new ArrayDeque<>();
    private List<Component> sidebar = List.of();

    Mc264ClientText(Mc264Adapter adapter, Mc264PlayerTab playerTab) {
        this.adapter = adapter;
        this.playerTab = playerTab;
    }

    /** Keeps the unflattened text of the message published as {@code seq}. */
    void retainMessage(long seq, Component text) {
        if (messages.size() >= MESSAGE_CAP) {
            messages.removeFirst();
        }
        messages.addLast(new Message(seq, text));
    }

    /** Keeps the unflattened title and lines behind the published sidebar. */
    void retainSidebar(List<Component> lines) {
        sidebar = lines;
    }

    void clearMessages() {
        messages.clear();
        sidebar = List.of();
    }

    @Override
    public long handle(int op, byte[] in, byte[] out) {
        Minecraft mc = Minecraft.getInstance();
        if (in.length != REQ_BYTES || out.length < 4 || mc == null || !mc.isSameThread()) {
            return HostQueryCodec.ERR_NOT_FOUND;
        }
        long index = Integer.toUnsignedLong(Mc264ServerMenu.le32(in, 8)) | (long) Mc264ServerMenu.le32(in, 12) << 32;
        byte[] runs = encodeRuns(lines(mc, in[0], index));
        int n = Math.min(runs.length, out.length - 4);
        PlayerOpsCodec.putLe32(out, 0, runs.length);
        System.arraycopy(runs, 0, out, 4, n);
        return 4L + n;
    }

    private List<Component> lines(Minecraft mc, int source, long index) {
        return switch (source) {
            case SOURCE_MESSAGE -> one(message(index));
            case SOURCE_SIDEBAR -> one(index >= 0L && index < sidebar.size() ? sidebar.get((int) index) : null);
            case SOURCE_TAB_ENTRY -> one(playerTab.entryName(index));
            case SOURCE_TAB_TEXT -> one(playerTab.text(index));
            case SOURCE_SCREEN_TITLE ->
                one(index == 0L && mc.gui != null && mc.gui.screen() != null ? mc.gui.screen().getTitle() : null);
            case SOURCE_MENU_SLOT -> stackLines(Mc264Adapter.openClientMenu(mc), index);
            case SOURCE_INVENTORY_SLOT ->
                stackLines(mc.player != null ? mc.player.inventoryMenu : null, index);
            case SOURCE_ENTITY -> one(entityText(adapter.resolveClientEntityForGlow(index)));
            case SOURCE_ACCOUNT -> account(mc.getUser().getName(), mc.getUser().getProfileId(), index);
            default -> List.of();
        };
    }

    static List<Component> account(String name, UUID id, long index) {
        return index == 0L ? one(Component.literal(name)) : index == 1L ? one(Component.literal(id.toString())) : List.of();
    }

    private Component message(long seq) {
        for (Message m : messages) {
            if (m.seq == seq) {
                return m.text;
            }
        }
        return null;
    }

    private static Component entityText(Entity entity) {
        if (entity instanceof Display.TextDisplay display) {
            Display.TextDisplay.TextRenderState state = display.textRenderState();
            return state != null ? state.text() : null;
        }
        return entity != null ? entity.getCustomName() : null;
    }

    private static List<Component> stackLines(AbstractContainerMenu menu, long index) {
        if (menu == null) {
            return List.of();
        }
        if (index == Integer.toUnsignedLong(HostQueryCodec.MENU_SLOT_CARRIED)) {
            return stackLines(menu.getCarried());
        }
        return index >= 0L && index < menu.slots.size() ? stackLines(menu.slots.get((int) index).getItem()) : List.of();
    }

    /** Returns the name and the lore lines of {@code stack}, styled as in its tooltip. */
    static List<Component> stackLines(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return List.of();
        }
        List<Component> lines = new ArrayList<>();
        lines.add(stack.getStyledHoverName());
        ItemLore lore = stack.get(DataComponents.LORE);
        if (lore != null) {
            lines.addAll(lore.styledLines());
        }
        return lines;
    }

    private static List<Component> one(Component text) {
        return text != null ? List.of(text) : List.of();
    }

    /** Encodes {@code lines} as {@code TextRunSpan} records, separated by unstyled {@code \n} runs. */
    static byte[] encodeRuns(List<Component> lines) {
        RunWriter w = new RunWriter();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) {
                w.append(NEW_LINE);
            }
            w.append(lines.get(i));
        }
        return w.out.toByteArray();
    }

    private static final class RunWriter {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private final StringBuilder text = new StringBuilder();
        private Style style = Style.EMPTY;

        void append(Component line) {
            StringDecomposer.iterateFormatted(line, Style.EMPTY, (pos, next, codePoint) -> {
                if (!sameLook(style, next)) {
                    flush();
                    style = next;
                }
                text.appendCodePoint(codePoint);
                return true;
            });
            flush();
        }

        private static boolean sameLook(Style a, Style b) {
            return java.util.Objects.equals(a.getColor(), b.getColor())
                && flags(a) == flags(b)
                && a.getFont().equals(b.getFont());
        }

        private static int flags(Style s) {
            return (s.isBold() ? 1 : 0)
                | (s.isItalic() ? 2 : 0)
                | (s.isUnderlined() ? 4 : 0)
                | (s.isStrikethrough() ? 8 : 0)
                | (s.isObfuscated() ? 16 : 0);
        }

        private void flush() {
            if (text.isEmpty()) {
                return;
            }
            TextColor color = style.getColor();
            FontDescription desc = style.getFont();
            byte[] font = desc instanceof FontDescription.Resource res && !FontDescription.DEFAULT.equals(desc)
                ? res.id().toString().getBytes(StandardCharsets.UTF_8)
                : new byte[0];
            byte[] body = text.toString().getBytes(StandardCharsets.UTF_8);
            text.setLength(0);
            byte[] hdr = new byte[12];
            PlayerOpsCodec.putLe32(hdr, 0, color != null ? color.getValue() & 0x00FF_FFFF : 0);
            hdr[4] = (byte) flags(style);
            hdr[5] = (byte) (color != null ? 1 : 0);
            Mc264ServerMenu.putLe16(hdr, 6, font.length);
            PlayerOpsCodec.putLe32(hdr, 8, body.length);
            out.writeBytes(hdr);
            out.writeBytes(font);
            out.writeBytes(body);
        }
    }
}
