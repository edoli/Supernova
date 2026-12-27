"""Exercise the real Porter Binder on both test displays without reserving UiAutomation."""
import argparse
import re
import subprocess


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--live", choices=["read", "phone"],
                        help="Also allow the selected synthetic fixture to be shared with Skydive.")
    args = parser.parse_args()
    probe = args.live or "trees"
    adb = ["adb", "shell"]

    def shell(*parts):
        return subprocess.check_output(adb + list(parts), timeout=20, encoding="utf8", errors="replace")

    if "showing=false" not in shell("dumpsys", "window", "policy"):
        raise RuntimeError("Device locked")
    apk = shell("pm", "path", "com.supernova.agent").strip().removeprefix("package:")
    if not re.fullmatch(r"/data/app/[a-zA-Z0-9=~._/-]+/base.apk", apk):
        raise RuntimeError("Unexpected Agent install path")
    starter = apk.removesuffix("/base.apk") + "/lib/arm64/libporter.so"
    if probe != "read":
        target = "com.supernova.controlsfixture/.Board" if probe == "trees" else (
            "com.supernova.agent.test/com.supernova.agent.PhoneBoard")
        if "Status: ok" not in shell("am", "start", "-W", "-S", "-n", target,
                                     "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER"):
            raise RuntimeError("Could not open the fixture")
    command = adb + ["am", "instrument", "-w", "-e", "engine", "production", "-e", "count", "1",
                     "-e", "share", "approved", "-e", "probe", probe, "-e", "externalStarter", "true",
                     "com.supernova.agent.test/com.supernova.agent.ScreenLab"]
    with subprocess.Popen(command, stdout=subprocess.PIPE, encoding="utf8", errors="replace") as test:
        done = False
        for line in test.stdout:
            print(line, end="", flush=True)
            if "awaiting_porter" in line:
                shell(starter)
            if "lab_finished" in line:
                done = True
        if test.wait() or not done:
            raise RuntimeError("Probe did not finish cleanly")


if __name__ == "__main__":
    main()
