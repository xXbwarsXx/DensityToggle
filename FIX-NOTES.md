# Why the v4 build crashed d8, and what changed in v4.1

## Symptom

```
Error in build/classes/com/dt/toggle/AppPickerActivity$1.class:
java.lang.NullPointerException: Cannot invoke "String.length()" because "<parameter1>" is null
```

R8 8.2.2-dev, shipped inside build-tools 34.0.0.

## Cause

`AppPickerActivity$1` was never a class I wrote. Two separate things produce
unnamed `$N` classes, and v4 had both:

1. **Anonymous inner classes** (every `new View.OnClickListener() {...}`).
   These carry `inner_name = null` in their `InnerClasses` attribute, which is
   legal and normal - anonymous classes have no source name.

2. **A synthetic accessor class.** `private static class Entry` has a private
   constructor. When the enclosing class calls `new Entry()`, javac emits a
   package-private bridge constructor `Entry(AppPickerActivity$1)` plus a
   throwaway class `AppPickerActivity$1` purely to make that signature unique.
   It too has no name.

R8 8.2.2 dereferences that name without a null check.

## Fix

Remove every construct that generates an unnamed class:

- Activities implement their own listener interfaces; the specific control is
  identified by `View.setTag()` and dispatched in `onClick` / `onCheckedChanged`.
- `WatchService` implements `Runnable` instead of posting an anonymous one.
- The `Comparator` became a named `static class LabelComparator`.
- `private` dropped from the nested `Entry` and `LabelComparator` classes, so
  no synthetic accessor is generated.

Verified: `javac` output now contains no `$<digit>` classes at all.

    AppPickerActivity$Entry.class
    AppPickerActivity$LabelComparator.class
    AppPickerActivity.class
    Density.class
    MainActivity.class
    Prefs.class
    WatchService.class

## Keep this in mind when editing

Adding an anonymous listener, a lambda, or a `private` nested class whose
constructor is called from the outer class will reintroduce the crash. Check
with:

    ls build/classes/com/dt/toggle/ | grep -E '\$[0-9]'

Empty output means it will dex.

## Fallback if it still fails

A different R8 version dodges the bug regardless of source shape:

    sdkmanager "build-tools;35.0.0"

`build-macos.sh` skips 34.0.0 automatically and falls back through several
dexing strategies. Confirmed fix: build-tools 35.0.0 dexes this project cleanly.
