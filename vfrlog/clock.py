"""Time as the session, client, simulator and recorder see it.

They take a clock instead of calling time.* so that tests can run minutes of
waiting (wake, reconnect) at once. Kotlin port: Clock.kt.
"""
import time


class SystemClock:
    def mono(self):
        """Seconds for timeouts and intervals."""
        return time.perf_counter()

    def wall(self):
        """Seconds since 1970, for timestamps in events and recordings."""
        return time.time()

    def sleep(self, s):
        if s > 0:
            time.sleep(s)

    def wait(self, event, s):
        """Sleep s seconds, or until the threading.Event is set."""
        if s > 0:
            event.wait(s)


SYSTEM = SystemClock()
