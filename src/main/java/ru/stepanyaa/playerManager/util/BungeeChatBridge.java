package ru.stepanyaa.playerManager.util;

import java.lang.reflect.*;
import org.bukkit.entity.Player;

final class BungeeChatBridge implements ChatMessages.Bridge {
    private final Class<?> base,action;
    private final Constructor<?> text,click,hover;
    private final Method extra,setClick,setHover,spigot,send;
    private volatile boolean broken;
    BungeeChatBridge() throws ReflectiveOperationException {
        ClassLoader loader=getClass().getClassLoader();
        base=Class.forName("net.md_5.bungee.api.chat.BaseComponent",false,loader);
        Class<?> component=Class.forName("net.md_5.bungee.api.chat.TextComponent",false,loader);
        Class<?> event=Class.forName("net.md_5.bungee.api.chat.ClickEvent",false,loader);
        action=Class.forName("net.md_5.bungee.api.chat.ClickEvent$Action",false,loader);
        Class<?> hoverEvent=Class.forName("net.md_5.bungee.api.chat.HoverEvent",false,loader);
        Class<?> hoverAction=Class.forName("net.md_5.bungee.api.chat.HoverEvent$Action",false,loader);
        text=component.getConstructor(String.class);click=event.getConstructor(action,String.class);
        extra=base.getMethod("addExtra",base);setClick=base.getMethod("setClickEvent",event);
        setHover=base.getMethod("setHoverEvent",hoverEvent);
        hover=hoverEvent.getConstructor(hoverAction,Array.newInstance(base,0).getClass());
        spigot=Player.class.getMethod("spigot");
        send=spigot.getReturnType().getMethod("sendMessage",Array.newInstance(base,0).getClass());
    }
    public boolean send(Player player,ChatMessages.Part[] parts) {
        if(broken)return false;
        try {
            Object root=text.newInstance("");
            for(ChatMessages.Part part:parts) {
                Object child=text.newInstance(part.text);
                if(part.action!=null)setClick.invoke(child,click.newInstance(action.getField(part.action).get(null),part.value));
                if(part.hover!=null){Object values=Array.newInstance(base,1);Array.set(values,0,text.newInstance(part.hover));setHover.invoke(child,hover.newInstance(hover.getParameterTypes()[0].getField("SHOW_TEXT").get(null),values));}
                extra.invoke(root,child);
            }
            Object values=Array.newInstance(base,1);Array.set(values,0,root);
            send.invoke(spigot.invoke(player),values);
            return true;
        }catch(ReflectiveOperationException|LinkageError|RuntimeException unsupported){broken=true;return false;}
    }
}
