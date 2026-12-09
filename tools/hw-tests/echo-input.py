# JetBrains port stdin test (motor-safe: no motors are touched).
# Reads one line with input() and greets it. Driven by
#   tools/hw-tests/ble-host.sh dist/rpc-e2e.js --hub <name> --repl   (bridge stdin.write)
from pybricks.tools import wait

x = input("name? ")
print("hello", x)
wait(100)
