package io.sentry;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.jetbrains.annotations.ApiStatus;

/**
 * Marks an element that a hybrid SDK (such as React Native, Flutter, .NET, or Unity) reaches by
 * name or value, where breaking it would not be caught as a change to customer API. That includes
 * internal API it calls, and anything it relies on without a compiler check, whatever the element's
 * visibility: a private field it sets by name through JNI, a file it reads, a class name it
 * compares, or the order of enum constants. Check the hybrid SDKs before changing, moving, or
 * removing a marked element.
 *
 * <p>The marker is needed because hybrid SDKs may call the element through bindings, JNI, or
 * reflection by name, so a break shows up only at runtime.
 *
 * <p>The marker doesn't affect keep rules or minification: R8 can still rename or remove a marked
 * element unless a keep rule covers it.
 */
@ApiStatus.Internal
// The hybrid SDK API dump reads the marker from the bytecode.
@Retention(RetentionPolicy.CLASS)
@Target({
  ElementType.TYPE,
  ElementType.METHOD,
  ElementType.CONSTRUCTOR,
  ElementType.FIELD,
})
public @interface HybridSdkApi {}
