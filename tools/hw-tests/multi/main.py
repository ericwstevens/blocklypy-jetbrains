# JetBrains port hardware fixture (print-only, motor-safe): a multi-file
# program; main imports the sibling module helper.py.
# Run: node dist/bridge.js --selftest run tools/hw-tests/multi/main.py [--name <hub>]
import helper

n = helper.greet("main")
print("main: greet returned", n)
print("main: step result", helper.run_step("double", lambda: n * 2))
print("main: done")
