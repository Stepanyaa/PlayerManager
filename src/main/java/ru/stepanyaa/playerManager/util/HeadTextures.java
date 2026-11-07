package ru.stepanyaa.playerManager.util;

import com.google.gson.*;
import org.bukkit.Bukkit;
import org.bukkit.inventory.meta.SkullMeta;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

public final class HeadTextures {
    private static final Method CREATE, GET_TEXTURES, SET_SKIN, SET_TEXTURES, SET_OWNER;
    static {
        Method create=null,get=null,skin=null,textures=null,owner=null;
        try {
            Class<?> profile=Class.forName("org.bukkit.profile.PlayerProfile");
            Class<?> texture=Class.forName("org.bukkit.profile.PlayerTextures");
            create=Bukkit.class.getMethod("createPlayerProfile",UUID.class,String.class);
            get=profile.getMethod("getTextures");
            skin=texture.getMethod("setSkin",URL.class);
            textures=profile.getMethod("setTextures",texture);
            owner=SkullMeta.class.getMethod("setOwnerProfile",profile);
        } catch (ReflectiveOperationException ignored) { create=null; }
        CREATE=create;GET_TEXTURES=get;SET_SKIN=skin;SET_TEXTURES=textures;SET_OWNER=owner;
    }
    private HeadTextures() { }
    public static URL skinUrl(String encoded) {
        if(encoded==null||encoded.isEmpty()||encoded.length()>32768)return null;
        try {
            JsonObject root=JsonParser.parseString(new String(Base64.getDecoder().decode(encoded),StandardCharsets.UTF_8)).getAsJsonObject();
            String value=root.getAsJsonObject("textures").getAsJsonObject("SKIN").get("url").getAsString();
            URL url=new URL(value);
            if(!("http".equals(url.getProtocol())||"https".equals(url.getProtocol()))
                    ||!"textures.minecraft.net".equalsIgnoreCase(url.getHost())
                    ||url.getUserInfo()!=null||url.getPort()!=-1||url.getQuery()!=null||url.getRef()!=null
                    ||!url.getPath().matches("/texture/[a-fA-F0-9]{32,128}"))return null;
            return url;
        }catch(Exception ignored){return null;}
    }
    public static boolean apply(SkullMeta meta,UUID id,String name,String encoded) {
        URL url=skinUrl(encoded);
        if(meta==null||id==null||url==null||CREATE==null)return false;
        try {
            String safeName=name!=null&&name.matches("[A-Za-z0-9_]{1,16}")?name:"PlayerManager";
            Object profile=CREATE.invoke(null,id,safeName);
            Object textures=GET_TEXTURES.invoke(profile);
            SET_SKIN.invoke(textures,url);
            
            try {
                JsonObject skin=JsonParser.parseString(new String(Base64.getDecoder().decode(encoded),StandardCharsets.UTF_8))
                        .getAsJsonObject().getAsJsonObject("textures").getAsJsonObject("SKIN");
                if(skin.has("metadata")&&"slim".equals(skin.getAsJsonObject("metadata").get("model").getAsString())) {
                    Class<?> model=Class.forName("org.bukkit.profile.PlayerTextures$SkinModel");
                    Object slim=model.getField("SLIM").get(null);
                    SET_SKIN.getDeclaringClass().getMethod("setSkin",URL.class,model).invoke(textures,url,slim);
                }
            }catch(Exception ignored){ }
            SET_TEXTURES.invoke(profile,textures);
            SET_OWNER.invoke(meta,profile);
            return true;
        }catch(ReflectiveOperationException|RuntimeException ignored){return false;}
    }
}
