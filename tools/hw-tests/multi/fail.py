# JetBrains port hardware fixture (print-only, motor-safe): a deliberate
# exception whose traceback spans two files:
#   fail.py <module> -> helper.py run_step -> fail.py explode (ValueError)
# Run: node dist/bridge.js --selftest run tools/hw-tests/multi/fail.py [--name <hub>]
import helper


def explode():
    raise ValueError("test traceback")


print("fail: before")
helper.run_step("explode", explode)
print("fail: not reached")
