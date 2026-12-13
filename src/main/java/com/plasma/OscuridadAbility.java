package com.plasma;

public enum OscuridadAbility {
    SHADOW("oscuridad_shadow", "Paso de sombras", 160),
    REGEN("oscuridad_regen", "Regeneración", 600),
    POSSESS("oscuridad_possess", "Tomar cuerpo", 1800),
    POISON("oscuridad_poison", "Veneno", 300),
    ENCHANT("oscuridad_enchant", "Encantar al azar", 600),
    ARROWS("oscuridad_arrows", "Lluvia de flechas", 700),
    SUMMON("oscuridad_summon", "Invocar aliado", 1200);

    public final String id;
    public final String label;
    public final int cooldown; // ticks (20 = 1 s)

    OscuridadAbility(String id, String label, int cooldown) {
        this.id = id;
        this.label = label;
        this.cooldown = cooldown;
    }
}
