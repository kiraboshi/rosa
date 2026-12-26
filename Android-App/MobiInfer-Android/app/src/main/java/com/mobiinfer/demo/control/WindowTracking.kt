package com.mobiinfer.demo.control

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.LayoutInflater
import android.view.View
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * The bookkeeping of the windows other than the Activity's own that belong to
 * it, such as a dialog's: roots are noted as they appear and dropped as they
 * go, and the Activity's own window is never among them. Without Android, so
 * that the rule is tried on the JVM.
 */
internal class RootWindows(private val own: Any) {
    private val roots = ArrayList<Any>()

    val live: List<Any>
        get() = synchronized(roots) { roots.toList() }

    /** Notes [root] when it is a window of its own; returns whether it was new. */
    fun attached(root: Any): Boolean = synchronized(roots) {
        if (root === own || roots.any { it === root }) return false
        roots += root
        true
    }

    fun detached(root: Any) = synchronized(roots) {
        roots.removeAll { it === root }
    }

    /** Forgets every root that is no longer attached, as [isAttached] says of it. */
    fun forgetGone(isAttached: (Any) -> Boolean) = synchronized(roots) {
        roots.removeAll { !isAttached(it) }
    }
}

/**
 * How the endpoint comes to see dialogs. A dialog is a window of its own,
 * which the Activity's own tree does not hold, and Android offers no way to
 * ask an Activity for its dialogs. What is public is this: a dialog made with
 * the Activity as its context inflates its layout through the Activity's
 * inflater, so an Activity may hand out an inflater whose factory notes every
 * root inflated for it, and each of those says when it is attached to a
 * window that is not the Activity's.
 *
 * The factory creates nothing: the view is made by the factory that was there
 * (AppCompat's), exactly as it would have been, and only watched. An Activity
 * hands out this inflater only while the control endpoint is on, so with it
 * off nothing in the app runs differently.
 *
 * Not seen here: popups such as a menu or the model list, whose views are
 * made in code and never inflated.
 */
internal object WindowTracking {

    private val lock = Any()
    private val roots = ArrayList<WeakReference<View>>()
    private val inflaters = WeakHashMap<Activity, Wrapped>()

    /** One Activity's wrapped inflater, and what it was made from. */
    private class Wrapped(val of: LayoutInflater, val next: LayoutInflater.Factory, val made: LayoutInflater)

    /**
     * The inflater for [activity]: [real], the one the Activity itself hands
     * out, with the noting factory; or simply that one when there is nothing
     * to note through.
     *
     * It must be [real] and not the base context's inflater, which is another
     * object: an Activity hands out a clone of that one, and AppCompat installs
     * its factory on whatever the Activity hands out while `onCreate` begins.
     * So until the factory is there, [real] is given as it is and not kept, and
     * the factory lands on it as it would have. A clone made after that carries
     * the factory (a clone copies the factories, and the inflater asks the one
     * set last first), and is kept until the Activity hands out another.
     */
    fun inflateThrough(activity: Activity, real: LayoutInflater?): LayoutInflater? {
        val next = real?.factory ?: return real
        synchronized(lock) {
            inflaters[activity]?.takeIf { it.of === real && it.next === next }?.let { return it.made }
        }
        val made = try {
            real.cloneInContext(activity).also { clone -> clone.setFactory2(Noting(next, activity)) }
        } catch (_: IllegalStateException) {
            // This Android does not let a factory be set on a clone. Dialogs work as before; they are simply not listed.
            real
        }
        synchronized(lock) { inflaters[activity] = Wrapped(real, next, made) }
        return made
    }

    private class Noting(private val next: LayoutInflater.Factory, private val activity: Activity) : LayoutInflater.Factory2 {

        override fun onCreateView(name: String, context: Context, attrs: android.util.AttributeSet): View? =
            next.onCreateView(name, context, attrs)

        override fun onCreateView(parent: View?, name: String, context: Context, attrs: android.util.AttributeSet): View? {
            val view = (next as? LayoutInflater.Factory2)?.onCreateView(parent, name, context, attrs)
                ?: next.onCreateView(name, context, attrs)
            // A layout inflated for no parent may be about to become a window of its own.
            if (parent == null && view != null) watchRoot(view)
            return view
        }

        private fun watchRoot(view: View) {
            view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    val root = v.rootView
                    // Only a window of its own, and only one made for this Activity.
                    if (root !== activity.window?.decorView && ownerOf(root.context) === activity) add(root)
                }

                override fun onViewDetachedFromWindow(v: View) {
                    // Children are detached before their parents, so the root is still the window here.
                    v.rootView?.let { remove(it) }
                }
            })
        }
    }

    fun add(root: View) {
        synchronized(lock) {
            roots.removeAll { it.get() === root || it.get() == null }
            roots += WeakReference(root)
        }
    }

    fun remove(root: View) {
        synchronized(lock) { roots.removeAll { it.get() === root || it.get() == null } }
    }

    /** The roots still attached, the newest last. */
    fun live(): List<View> = synchronized(lock) {
        val alive = roots.mapNotNull { it.get() }.filter { it.isAttachedToWindow }
        roots.clear()
        roots.addAll(alive.map { WeakReference(it) })
        alive
    }

    /** The Activity a view's context belongs to, through the wrappers a dialog puts around it. */
    fun ownerOf(context: Context?): Activity? {
        var at = context
        while (at is ContextWrapper) {
            if (at is Activity) return at
            val next = at.baseContext
            if (next === at) break
            at = next
        }
        return null
    }

    /** Forgets what was noted; for tests and for when the endpoint stops. */
    fun clear() {
        synchronized(lock) {
            roots.clear()
            inflaters.clear()
        }
    }
}
