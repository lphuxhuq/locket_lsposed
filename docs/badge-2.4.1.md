# Gold badge on Locket 2.4.1 — what the code actually does

Findings from decompiling `com.locket.Locket` 2.4.1 (versionCode 676, R8 repackaged to the
default package) pulled from the MuMu Player instance. Class names below are the R8 names
of *that* build; the shapes are what survives.

## The badge is an enum, and the wire format is a string

`ftb` is an enum with a single constant, serialized as:

```java
// yua.java:18x — the serializer registry
return nr2.t("com.locket.api.generated.ProfileBadge", ftb.values(),
             new String[]{"locket_gold"}, ...);
```

So the API type is `ProfileBadge`, the only member is `locket_gold`, and the app compares it
by identity: `... == ftb.b` where `ftb.b` is the singleton constant.

## Where the app decides "this avatar is gold"

Three UI compositions, all per user:

| File | Comparison | What it feeds |
|---|---|---|
| `q7.java:95` | `((ftb) wrapper.a) == ftb.b` | friend row model `ka6` |
| `c9.java:210` | `((ftb) wrapper.a) == ftb.b` | friend row model `bj7` |
| `mj5.java:305` | `Intrinsics.b(wrapper.b, new eog(ftb.b))` | **own** profile model `cj`, built next to `Intrinsics.b(wrapper.a, new eog("Gold"))` |

The own-profile site is the only one that also checks the RevenueCat entitlement `"Gold"`,
which is how it can be told apart from the friend rows.

## Where the badge value comes from

The values arrive as `fog` wrappers (`eog` = present, `cog` = absent) inside a generic
four-slot holder. `br6` is that holder; it is not badge-specific:

```java
// rp5.java:7x — the same holder is reused for four different API payloads
br6 entitlement = holders.get("subscription_entitlement");
br6 store       = holders.get("subscription_store");
br6 subscribed  = holders.get("first_subscribed_at");
```

That reuse is why there is no small "badge field" to patch: the badge is a wrapped value
read out of a generic holder, and the same holder type carries unrelated data.

## Where the badge is written

The app has its own write path, and it is already self-scoped:

```java
// zk5.java (a coroutine, launched from vl5.F(e2e, boolean z, ...))
pp6 request = new pp6(this.i ? ftb.b : null);   // GoldBadgeRequest(badge = LOCKET_GOLD | null)
repository.d(request, this);
```

`this.i` is the boolean the calling UI passes in; `false` clears the badge. `np6` is the
serializer for `com.locket.api.generated.GoldBadgeRequest`.

## Consequence for the module

- **Gold unlock (shipped, 1.4.0)** is a Remote Config gate: one key, one snapshot class,
  resolved by dex shape. That is why it was a ten-line hook.
- **Badge** has no equivalent single key. There are two honest options:
  1. **Local display** — patch the own-profile comparison (`mj5` site). Only this device
     sees the badge; the account and friends are untouched. Requires resolving two shapes
     (`ProfileBadge` enum and the `fog`/`eog` wrapper family) and cannot be verified by the
     agent, only by eye.
  2. **Real badge** — force the boolean in the app's own `GoldBadgeRequest` path so the
     toggle in Settings sends `locket_gold` for the signed-in account. Friends would see it;
     it is a real change to the account, and reversible only from the app.

## Notes for whoever continues

- `Intrinsics.areEqual` and `kotlin.jvm.internal.*` survive R8 by name — usable anchors.
- The enum constant name (`LOCKET_GOLD`) is *not* a dex field name: R8 strips enum field
  names to `a`/`b`/`c`, so a dex scan must recognise the enum by shape (ctor `(String,int)`
  plus one static self-typed field), not by constant name.
- `ftb.b` identity compares are compiled as `if_acmpeq`, so they cannot be hooked; the only
  hookable form is the own-profile `Intrinsics.areEqual` call.
