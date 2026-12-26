package com.marrow.mc264;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;

/** Unit tests for the style-run encoding behind {@code Ui.client_text}. */
public final class Mc264ClientTextTest {
    private static int checks;

    private record Run(int rgb, boolean hasColor, int flags, String font, String text) {}

    private static void check(Object expected, Object actual, String msg) {
        checks++;
        if (!expected.equals(actual)) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    public static void main(String[] args) {
        Style icons = Style.EMPTY.withFont(new FontDescription.Resource(Identifier.parse("example:icons")));
        Component line = Component.literal("a")
            .append(Component.literal("b").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD))
            .append(Component.literal("\uE001").withStyle(icons));
        check(List.of(
            new Run(0, false, 0, "", "a"),
            new Run(0xFFAA00, true, 1, "", "b"),
            new Run(0, false, 0, "example:icons", "\uE001")
        ), decode(Mc264ClientText.encodeRuns(List.of(line))), "siblings keep color, flags, and font");

        check(List.of(
            new Run(0, false, 0, "", "x"),
            new Run(0x55FF55, true, 0, "", "y"),
            new Run(0x55FF55, true, 2, "", "z"),
            new Run(0, false, 0, "", "\n"),
            new Run(0, false, 0, "", "next")
        ), decode(Mc264ClientText.encodeRuns(List.of(Component.literal("x\u00a7ay\u00a7oz"), Component.literal("next")))),
            "legacy codes become styles and lines are split by a newline run");

        check(List.of(new Run(0, false, 0, "", "oneTwo")), decode(Mc264ClientText.encodeRuns(List.of(
            Component.literal("one").append(Component.literal("Two").withStyle(s -> s.withInsertion("ignored")))
        ))), "parts that look the same are one run");
        check(0, Mc264ClientText.encodeRuns(List.of()).length, "no text encodes to nothing");

        UUID id = new UUID(1L, 2L);
        check("Alex", Mc264ClientText.account("Alex", id, 0L).getFirst().getString(), "account index 0 is the name");
        check("00000000-0000-0001-0000-000000000002", Mc264ClientText.account("Alex", id, 1L).getFirst().getString(),
            "account index 1 is the UUID with dashes");
        check(List.of(), Mc264ClientText.account("Alex", id, 2L), "other account indices are empty");
        System.out.println("[Mc264ClientTextTest] PASS (" + checks + " checks)");
    }

    private static List<Run> decode(byte[] runs) {
        ByteBuffer b = ByteBuffer.wrap(runs).order(ByteOrder.LITTLE_ENDIAN);
        List<Run> out = new ArrayList<>();
        while (b.hasRemaining()) {
            int rgb = b.getInt();
            int flags = b.get();
            boolean hasColor = b.get() == 1;
            byte[] font = new byte[b.getShort()];
            byte[] text = new byte[b.getInt()];
            b.get(font).get(text);
            out.add(new Run(rgb, hasColor, flags,
                new String(font, StandardCharsets.UTF_8), new String(text, StandardCharsets.UTF_8)));
        }
        return out;
    }
}
