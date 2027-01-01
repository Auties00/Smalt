"""What a run has to state before it may count as clean, for harness.py, fuzz.py and any script of lists of cases."""

import collections
import os
import re

# the families of skips (Skip.Family) that say that the machine lacks something, not that a case does not apply
MISSING = ("oracle", "device", "env", "data")

# the families that say that a case does not apply; a reason of no known family counts as a case that was lost
DOES_NOT_APPLY = ("input", "platform")

# <case>=<reason>, or <reason>=<how many cases>
BY_NUMBER = re.compile(r"(.+)=(\d+)")


def environment(may_miss):
    """The environment of a run: a tool that is missing fails its test, unless the run says that it may miss one, which
    then skips and is judged by the count."""
    tools = any(one.startswith("oracle:") or "=oracle:" in one for one in may_miss)
    return dict(os.environ, SMALT_TEST_REQUIRE_ORACLES="" if tools else "true")


class Counts:
    """The cases of a run: every planned one ran, was skipped with a reason, was rejected, or never ended."""

    def __init__(self, planned):
        self.planned = planned
        self.run = 0
        self.skipped = collections.Counter()
        self.missed = []
        self.rejected = []
        self.expected_rejections = 0
        # None: nothing was planted
        self.unchanged = None
        self.expected_unchanged = 0
        # cases that were reported more than once
        self.repeated = []

    def skip(self, case, reason):
        self.skipped[reason] += 1
        if reason.split(":")[0] not in DOES_NOT_APPLY or ":" not in reason:
            self.missed.append((case, reason))

    def line(self):
        ended = self.run + sum(self.skipped.values()) + len(self.rejected) + self.expected_rejections
        reasons = ", ".join(f"{reason} {count}" for reason, count in sorted(self.skipped.items()))
        return (f"planned {self.planned}, run {self.run}, skipped {sum(self.skipped.values())}"
                + (f" ({reasons})" if reasons else "")
                + f", rejected {len(self.rejected) + self.expected_rejections}"
                + (f" ({self.expected_rejections} listed)" if self.expected_rejections else "")
                + f", never ended {self.planned - ended}, planted but unchanged "
                + ("none planted" if self.unchanged is None else str(len(self.unchanged) + self.expected_unchanged)
                   + (f" ({self.expected_unchanged} listed)" if self.expected_unchanged else "")))

    def problems(self, may_miss=()):
        """Returns why the run does not count, whatever its cases said. A skip because the machine lacks something counts
        only if it is named, as <case>=<reason>, or as <reason>=<how many> where many cases miss the same: one more or
        one less is another run than the one that was meant. Most of the cases have to run all the same."""
        found = []
        if self.planned == 0:
            return ["no case was planned: nothing was checked"]
        if self.run == 0:
            found.append("no case ran: nothing was checked")
        lost = self.planned - self.run - sum(self.skipped.values()) - len(self.rejected) - self.expected_rejections
        if lost:
            found.append(f"{lost} of {self.planned} planned cases never ended")
        # the checks of another system are no loss
        skipped = sum(number for reason, number in self.skipped.items() if not reason.startswith("platform:"))
        if skipped > self.run > 0:
            found.append(f"{skipped} cases were skipped and only {self.run} ran")
        found += [f"reported more than once: {case}" for case in self.repeated]
        names, numbers = set(), {}
        for one in may_miss:
            number = BY_NUMBER.fullmatch(one)
            if number:
                numbers[number.group(1)] = int(number.group(2))
            else:
                names.add(one)
        missed = collections.Counter(reason for case, reason in self.missed if f"{case}={reason}" not in names)
        found += [f"did not run: {case}={reason} (--may-miss accepts it by this name)" for case, reason in self.missed
                  if f"{case}={reason}" not in names and reason not in numbers]
        found += [f"{missed[reason]} cases miss {reason}, not {number} as --may-miss says"
                  for reason, number in numbers.items() if missed[reason] != number]
        found += [f"--may-miss {one} names no case that was skipped"
                  for one in sorted(names - {f"{case}={reason}" for case, reason in self.missed})]
        found += [f"rejected: {one}" for one in self.rejected]
        found += [f"planted, and nothing changed: {one}" for one in self.unchanged or []]
        return found
