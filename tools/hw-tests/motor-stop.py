# =============================================================================
#  OPT-IN MOTOR TEST. RUN ONLY WITH THE EXPLICIT APPROVAL OF THE PERSON AT THE
#  ROBOT, EACH TIME. NEVER RUN AUTOMATICALLY: not from CI, e2e scripts, the
#  selftest, or a coding agent.
# =============================================================================
# Purpose: check that Stop (the IDE's Stop button, or the bridge `stop` request)
# halts a running motor (JetBrains port, Phase 3).
#
# Before running:
#   - a motor on Port A, robot on a stand or wheels off the table, nothing
#     attached that can hit anything or anyone;
#   - a person watching, ready to press the hub's center button.
#
# What it does: Motor(Port.A).run(200) (slow, 200 deg/s) for at most 20 s and
# prints a heartbeat every second. Press Stop: the motor must halt at once and
# the heartbeats must stop. Without Stop, the program stops the motor itself
# after 20 s.
from pybricks.pupdevices import Motor
from pybricks.parameters import Port
from pybricks.tools import wait

motor = Motor(Port.A)
print("motor-stop: Port A at 200 deg/s for up to 20 s - press Stop now")
motor.run(200)
try:
    for second in range(1, 21):
        wait(1000)
        print("heartbeat", second, "s, angle", motor.angle())
finally:
    motor.stop()
print("motor-stop: 20 s passed without Stop; the program stopped the motor")
