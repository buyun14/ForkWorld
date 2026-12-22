package com.forkworld.neoforge.command;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;

import java.net.URI;

/**
 * Rich clickable chat UI helpers using MC 26.3 ClickEvent/HoverEvent records.
 * Works for all vanilla/unmodded clients with zero client-side installation required.
 */
public final class ChatUi {
    private ChatUi() {
    }

    public static MutableComponent button(String label, ChatFormatting color, String runCommand, String hoverText) {
        return Component.literal("[" + label + "]")
                .withStyle(style -> style
                        .withColor(color)
                        .withBold(true)
                        .withClickEvent(new ClickEvent.RunCommand(runCommand))
                        .withHoverEvent(new HoverEvent.ShowText(Component.literal(hoverText))));
    }

    public static MutableComponent suggestButton(String label, ChatFormatting color, String command, String hoverText) {
        return Component.literal("[" + label + "]")
                .withStyle(style -> style
                        .withColor(color)
                        .withClickEvent(new ClickEvent.SuggestCommand(command))
                        .withHoverEvent(new HoverEvent.ShowText(Component.literal(hoverText))));
    }

    public static MutableComponent copyButton(String label, ChatFormatting color, String textToCopy, String hoverText) {
        return Component.literal("[" + label + "]")
                .withStyle(style -> style
                        .withColor(color)
                        .withClickEvent(new ClickEvent.CopyToClipboard(textToCopy))
                        .withHoverEvent(new HoverEvent.ShowText(Component.literal(hoverText))));
    }

    public static MutableComponent urlButton(String label, ChatFormatting color, String url, String hoverText) {
        return Component.literal("[" + label + "]")
                .withStyle(style -> style
                        .withColor(color)
                        .withUnderlined(true)
                        .withClickEvent(new ClickEvent.OpenUrl(URI.create(url)))
                        .withHoverEvent(new HoverEvent.ShowText(Component.literal(hoverText))));
    }

    public static MutableComponent hoverText(String text, ChatFormatting color, String tooltip) {
        return Component.literal(text)
                .withStyle(style -> style
                        .withColor(color)
                        .withHoverEvent(new HoverEvent.ShowText(Component.literal(tooltip))));
    }
}
