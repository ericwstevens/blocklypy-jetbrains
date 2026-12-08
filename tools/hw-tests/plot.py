# JetBrains port datalog test (motor-safe: no motors are touched).
# Prints a `plot:` header and 30 rows, 100 ms apart: battery voltage (V),
# a sine and a cosine computed on the hub. The bridge turns these lines into
# `plot` notifications; `plot.export` writes them to a CSV.
# Run with:  node dist/bridge.js --selftest run tools/hw-tests/plot.py [--name <hub>]
#        or: tools/hw-tests/ble-host.sh dist/rpc-e2e.js --hub <name> --plot
from pybricks.hubs import ThisHub
from pybricks.tools import wait
from umath import cos, pi, sin

hub = ThisHub()

print("plot: start voltage, sine, cosine")
for i in range(30):
    a = 2 * pi * i / 15
    v = hub.battery.voltage() / 1000
    print("plot: {:.3f}, {:.3f}, {:.3f}".format(v, sin(a), cos(a)))
    wait(100)
print("plot: end")
print("rows: 30")
