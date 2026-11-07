package ru.stepanyaa.playerManager.util;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import org.bukkit.inventory.Inventory;
import org.bukkit.potion.PotionEffectType;

public final class BukkitCompat {
    private static final Method GET_TOP=topMethod();
    private BukkitCompat(){ }
    private static Method topMethod(){
        try{return Class.forName("org.bukkit.inventory.InventoryView").getMethod("getTopInventory");}
        catch(ReflectiveOperationException error){throw new ExceptionInInitializerError(error);}
    }
    
    public static Inventory topInventory(Object view){
        try{return (Inventory)GET_TOP.invoke(view);}
        catch(IllegalAccessException|InvocationTargetException error){throw new IllegalStateException("Cannot read inventory view",error);}
    }
    public static PotionEffectType slowness(){
        PotionEffectType type=PotionEffectType.getByName("SLOWNESS");
        if(type==null)type=PotionEffectType.getByName("SLOW");
        if(type==null)throw new IllegalStateException("This API has no slowness potion effect");
        return type;
    }
}
