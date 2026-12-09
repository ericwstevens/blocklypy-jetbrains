# JetBrains port hardware smoke test (motor-safe: no motors are touched).
# Run with:  node dist/bridge.js --selftest run tools/hw-tests/hello.py [--name <hub>]
from pybricks.hubs import PrimeHub
from pybricks.parameters import Color
from pybricks.tools import wait

hub = PrimeHub()

for i in range(1, 4):
    print("hello", i)
    wait(100)

hub.light.on(Color.GREEN)
print("light: green")

hub.speaker.volume(30)
hub.speaker.beep(880, 150)
print("beep: done")

voltage = hub.battery.voltage()
print("battery_mV:", voltage)

wait(300)
hub.light.on(Color.BLUE)
print("done")
