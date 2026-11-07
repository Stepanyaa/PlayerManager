package ru.stepanyaa.playerManager.util;

import java.lang.reflect.*;
import org.bukkit.entity.Player;

final class AdventureChatBridge implements ChatMessages.Bridge {
    private final Class<?> audience;
    private final Object serializer;
    private final Method deserialize,append,click,run,suggest,hover,showText,send,empty;
    private volatile boolean broken;
    AdventureChatBridge() throws ReflectiveOperationException {
        ClassLoader loader=getClass().getClassLoader();
        Class<?> component=Class.forName("net.kyori.adventure.text.Component",false,loader);
        Class<?> legacy=Class.forName("net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer",false,loader);
        Class<?> clickEvent=Class.forName("net.kyori.adventure.text.event.ClickEvent",false,loader);
        Class<?> hoverEvent=Class.forName("net.kyori.adventure.text.event.HoverEvent",false,loader);
        Class<?> hoverSource=Class.forName("net.kyori.adventure.text.event.HoverEventSource",false,loader);
        audience=Class.forName("net.kyori.adventure.audience.Audience",false,loader);
        serializer=legacy.getMethod("legacySection").invoke(null);deserialize=legacy.getMethod("deserialize",String.class);
        empty=component.getMethod("empty");append=component.getMethod("append",component);click=component.getMethod("clickEvent",clickEvent);
        run=clickEvent.getMethod("runCommand",String.class);suggest=clickEvent.getMethod("suggestCommand",String.class);
        hover=component.getMethod("hoverEvent",hoverSource);showText=hoverEvent.getMethod("showText",component);
        send=audience.getMethod("sendMessage",component);
    }
    public boolean send(Player player,ChatMessages.Part[] parts) {
        if(broken||!audience.isInstance(player))return false;
        try {
            Object root=empty.invoke(null);
            for(ChatMessages.Part part:parts) {
                Object child=deserialize.invoke(serializer,part.text);
                if(part.action!=null)child=click.invoke(child,("RUN_COMMAND".equals(part.action)?run:suggest).invoke(null,part.value));
                if(part.hover!=null)child=hover.invoke(child,showText.invoke(null,deserialize.invoke(serializer,part.hover)));
                root=append.invoke(root,child);
            }
            send.invoke(player,root);return true;
        }catch(ReflectiveOperationException|LinkageError|RuntimeException unsupported){broken=true;return false;}
    }
}
