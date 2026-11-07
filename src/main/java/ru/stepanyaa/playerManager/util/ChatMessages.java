package ru.stepanyaa.playerManager.util;

import org.bukkit.entity.Player;

public final class ChatMessages {
    public static final class Part {
        public final String text, action, value, hover;
        private Part(String text,String action,String value,String hover) {
            this.text=text;this.action=action;this.value=value;this.hover=hover;
        }
        public Part hover(String hover){return new Part(text,action,value,hover);}
    }
    interface Bridge { boolean send(Player player,Part[] parts); }
    private static final class OptionalBridges {
        static final Bridge ADVENTURE=adventure(), BUNGEE=bungee();
        private static Bridge adventure(){try{return new AdventureChatBridge();}catch(ReflectiveOperationException|LinkageError|RuntimeException absent){return null;}}
        private static Bridge bungee(){try{return new BungeeChatBridge();}catch(ReflectiveOperationException|LinkageError|RuntimeException absent){return null;}}
    }
    private ChatMessages() { }
    public static Part text(String text){return new Part(text,null,null,null);}
    public static Part run(String text,String command){return new Part(text,"RUN_COMMAND",command,null);}
    public static Part suggest(String text,String value){return new Part(text,"SUGGEST_COMMAND",value,null);}
    public static void send(Player player,Part... parts) {
        if(OptionalBridges.ADVENTURE!=null&&OptionalBridges.ADVENTURE.send(player,parts))return;
        if(OptionalBridges.BUNGEE!=null&&OptionalBridges.BUNGEE.send(player,parts))return;
        StringBuilder plain=new StringBuilder();
        for(Part part:parts){plain.append(part.text);if(part.value!=null&&!part.text.contains(part.value.trim()))plain.append(" [").append(part.value.trim()).append(']');}
        player.sendMessage(plain.toString());
    }
}
