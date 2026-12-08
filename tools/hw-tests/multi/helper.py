# JetBrains port hardware fixture (print-only, motor-safe): the sibling module
# that main.py and fail.py in this folder import.


def greet(name):
    print("helper: hello,", name)
    return len(name)


def run_step(label, fn):
    print("helper: step", label)
    return fn()
