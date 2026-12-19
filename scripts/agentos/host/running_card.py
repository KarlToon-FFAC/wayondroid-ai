"""Mirror the Kotlin running-card navigation in the pinned debug APK overlay.

build.ps1 checks the base hash before decoding. Only the card's primary
callback and the launch guard change; the overflow retains onCardClick.
"""
from pathlib import Path
import subprocess
import sys
import zipfile


def replace_once(path, anchor, replacement):
    source = path.read_text(encoding="utf-8")
    if source.count(anchor) != 1:
        raise RuntimeError(f"Unexpected navigation code in {path.name}")
    path.write_text(source.replace(anchor, replacement), encoding="utf-8")


def patch(tool, source):
    scratch = source.parent / "running-card"
    scratch.mkdir()
    # Isolate just the two application DEX files. Apktool expects a primary DEX.
    mapping = {"classes.dex": "classes11.dex", "classes5.dex": "classes5.dex"}
    with zipfile.ZipFile(scratch / "input.apk", "w") as apk:
        for name, original in mapping.items():
            apk.write(source / original, name)
    root = scratch / "decoded"
    apktool = ["java", "-jar", str(tool)]
    subprocess.run(apktool + ["d", "-r", str(scratch / "input.apk"), "-o", str(root)], check=True)

    package = "com/hexadecinull/vineos"
    instance = f"L{package}/data/models/VMInstance;"
    status = f"L{package}/data/models/VMStatus;"
    card = root / "smali" / package / "ui/components/InstanceCardKt.smali"
    callback = f"L{package}/ui/components/InstanceCardKt$$ExternalSyntheticLambda2;"
    anchor = f"""    new-instance v8, {callback}

    invoke-direct {{v8, v4, v1}}, {callback}-><init>(Lkotlin/jvm/functions/Function1;{instance})V"""
    # p1 is the display callback. v4 is the original details callback.
    replace_once(card, anchor, f"""    invoke-virtual {{v1}}, {instance}->getStatus(){status}
    move-result-object v8
    sget-object v15, {status}->RUNNING:{status}
    if-ne v8, v15, :agentos_details
    move-object/from16 v15, p1
    goto :agentos_card
    :agentos_details
    move-object v15, v4
    :agentos_card
    new-instance v8, {callback}
    invoke-direct {{v8, v15, v1}}, {callback}-><init>(Lkotlin/jvm/functions/Function1;{instance})V
    const/4 v15, 0x0""")

    main = root / "smali_classes5" / package / "MainActivityKt.smali"
    launch = f"    invoke-virtual {{p0, p2}}, L{package}/ui/viewmodel/HomeViewModel;->launchInstance({instance})V"
    replace_once(main, launch, f"""    invoke-virtual {{p2}}, {instance}->getStatus(){status}
    move-result-object v0
    sget-object v1, {status}->RUNNING:{status}
    if-eq v0, v1, :agentos_display
{launch}
    :agentos_display""")

    result = scratch / "output.apk"
    subprocess.run(apktool + ["b", str(root), "-o", str(result)], check=True)
    with zipfile.ZipFile(result) as apk:
        for name, original in mapping.items():
            (source / original).write_bytes(apk.read(name))


if __name__ == "__main__":
    patch(Path(sys.argv[1]), Path(sys.argv[2]))
