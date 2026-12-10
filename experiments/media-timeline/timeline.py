"""Coverage on the media clock. Integer units avoid rounding a sample or a frame away."""
class Intervals:
    def __init__(self):
        self.end = 0
        self.max_gap = 0
        self.overlap = 0
        self.count = 0

    def push(self, start, end):
        if end <= start:
            raise ValueError('Empty interval')
        self.max_gap = max(self.max_gap, start - self.end)
        self.overlap += max(0, self.end - start)
        self.end = max(self.end, end)
        self.count += 1

    def finish(self, expected_end):
        self.max_gap = max(self.max_gap, expected_end - self.end)
        return self.max_gap == 0 and self.overlap == 0 and self.end == expected_end
