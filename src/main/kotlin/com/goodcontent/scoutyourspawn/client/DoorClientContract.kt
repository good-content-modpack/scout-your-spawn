package com.goodcontent.scoutyourspawn.client

import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType

/** Validate the exact optional binary API before Scout advertises its action or installs listeners. */
internal object DoorClientContract {
    fun compatible(action: Class<*>, state: Class<*>, overlay: Class<*>, hud: Class<*>?,
                   screen: Class<*>, component: Class<*>, vector: Class<*>): Boolean {
        if (hud == null || !action.isInterface) return false
        val lookup = MethodHandles.publicLookup()
        val void = Void.TYPE
        val flag = Boolean::class.javaPrimitiveType!!
        fun type(result: Class<*>, vararg args: Class<*>) = MethodType.methodType(result, args.toList())
        return try {
            lookup.findVirtual(action, "state", type(state, screen))
            lookup.findVirtual(action, "request", type(void, screen))
            lookup.findVirtual(action, "close", type(void, screen))
            lookup.findConstructor(state, type(void, flag, flag, component))
            lookup.findStatic(state, "hidden", type(state))
            lookup.findVirtual(state, "available", type(flag))
            lookup.findVirtual(state, "pending", type(flag))
            lookup.findVirtual(state, "error", type(component))
            lookup.findStatic(overlay, "registerScoutAction", type(void, action))
            lookup.findStatic(hud, "prepare", type(void, screen))
            lookup.findStatic(hud, "start", type(void, String::class.java, vector))
            lookup.findStatic(hud, "stop", type(void))
            lookup.findStatic(hud, "tick", type(void, flag, String::class.java))
            true
        } catch (_: ReflectiveOperationException) {
            false
        } catch (_: LinkageError) {
            false
        }
    }
}
