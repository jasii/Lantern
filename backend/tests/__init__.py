import os

# The background loudness scan stays off in tests; the ones that need it call the worker's functions directly.
os.environ.setdefault("LOUDNESS_SCAN", "0")
# Neither does the store age lookup, which would ask a real website.
os.environ.setdefault("STORE_AGES", "0")
