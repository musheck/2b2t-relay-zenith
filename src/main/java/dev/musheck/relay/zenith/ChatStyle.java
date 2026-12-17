package dev.musheck.relay.zenith;

import java.util.ArrayList;
import java.util.List;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.Style;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;

/** 2b2t whisper formatting: {@code Name whispers: text} and {@code to Name: text}, with an icon in front. */
public final class ChatStyle {
    private ChatStyle() {}

    public static final class Saved {
        public int prefixColor = 0xFF55FF;
        public boolean prefixBold, prefixItalic;
        public int textColor = 0xFF55FF;
        public boolean textBold, textItalic;

        Style prefix() {
            return style(prefixColor, prefixBold, prefixItalic);
        }

        Style text() {
            return style(textColor, textBold, textItalic);
        }

        private static Style style(int color, boolean bold, boolean italic) {
            return Style.style(TextColor.color(color))
                .decoration(TextDecoration.BOLD, bold)
                .decoration(TextDecoration.ITALIC, italic);
        }
    }

    /** Captures the style of a real whisper: the prefix at the start, the text where the message begins. */
    static Saved capture(Component component, String plain, String message) {
        List<int[]> ranges = new ArrayList<>();
        List<Style> styles = new ArrayList<>();
        flatten(component, Style.empty(), ranges, styles, new int[] {0});
        int textStart = Math.max(0, Math.min(plain.length() - message.length(), plain.length() - 1));
        Style p = styleAt(ranges, styles, 0);
        Style t = styleAt(ranges, styles, textStart);
        Saved s = new Saved();
        s.prefixColor = p.color() == null ? 0xFFFFFF : p.color().value();
        s.prefixBold = p.decoration(TextDecoration.BOLD) == TextDecoration.State.TRUE;
        s.prefixItalic = p.decoration(TextDecoration.ITALIC) == TextDecoration.State.TRUE;
        s.textColor = t.color() == null ? 0xFFFFFF : t.color().value();
        s.textBold = t.decoration(TextDecoration.BOLD) == TextDecoration.State.TRUE;
        s.textItalic = t.decoration(TextDecoration.ITALIC) == TextDecoration.State.TRUE;
        return s;
    }

    private static void flatten(Component c, Style parent, List<int[]> ranges, List<Style> styles, int[] pos) {
        Style style = c.style().merge(parent, Style.Merge.Strategy.IF_ABSENT_ON_TARGET);
        if (c instanceof TextComponent t && !t.content().isEmpty()) {
            ranges.add(new int[] {pos[0], pos[0] + t.content().length()});
            styles.add(style);
            pos[0] += t.content().length();
        }
        for (Component child : c.children()) flatten(child, style, ranges, styles, pos);
    }

    private static Style styleAt(List<int[]> ranges, List<Style> styles, int index) {
        for (int i = 0; i < ranges.size(); i++) {
            if (index >= ranges.get(i)[0] && index < ranges.get(i)[1]) return styles.get(i);
        }
        return Style.empty();
    }

    private static Component icon(String icon, String hover) {
        return Component.text(icon + " ", NamedTextColor.AQUA).hoverEvent(HoverEvent.showText(Component.text(hover)));
    }

    static Component incoming(Saved style, String icon, String name, String text, String warning) {
        String hover = "Received through 2B2T Relay (end-to-end encrypted)" + (warning == null ? "" : "\n⚠ " + warning);
        return Component.text()
            .append(icon(icon, hover))
            .append(Component.text(name + " whispers: ").style(style.prefix()))
            .append(Component.text(text).style(style.text()))
            .build();
    }

    static Component outgoing(Saved style, String icon, String name, String text) {
        return Component.text()
            .append(icon(icon, "Sent through 2B2T Relay (end-to-end encrypted)"))
            .append(Component.text("to " + name + ": ").style(style.prefix()))
            .append(Component.text(text).style(style.text()))
            .build();
    }

    static Component notice(String text) {
        return Component.text("[Relay] ", NamedTextColor.DARK_AQUA).append(Component.text(text, NamedTextColor.GRAY));
    }
}
