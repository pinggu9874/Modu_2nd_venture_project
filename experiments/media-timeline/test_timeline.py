import unittest
from timeline import Intervals

class TimelineChecks(unittest.TestCase):
    def summarize(self, intervals, end):
        coverage=Intervals()
        for start,stop in intervals:
            coverage.push(start,stop)
        return coverage.finish(end), coverage

    def test_whole_second_from_quantized_30fps_pts(self):
        ok,result=self.summarize([(i*1000000//30,(i+1)*1000000//30) for i in range(30)],1000000)
        self.assertTrue(ok)
        self.assertEqual(result.count,30)

    def test_server_missing_one_frame_despite_full_envelope(self):
        ok,result=self.summarize([(i*1000000//30,(i+1)*1000000//30) for i in range(30) if i!=15],1000000)
        self.assertFalse(ok)
        self.assertEqual((result.count,result.max_gap),(29,33333))

    def test_missing_first_audio_piece(self):
        ok,result=self.summarize([(4000,8000)],8000)
        self.assertFalse(ok)
        self.assertEqual(result.max_gap,4000)

    def test_missing_last_audio_sample(self):
        ok,result=self.summarize([(0,7999)],8000)
        self.assertFalse(ok)
        self.assertEqual(result.max_gap,1)

    def test_overlapping_or_reversed_packets(self):
        ok,result=self.summarize([(0,4000),(4000,8000),(0,4000)],8000)
        self.assertFalse(ok)
        self.assertGreater(result.overlap,0)

    def test_empty_stream(self):
        ok,result=self.summarize([],14400)
        self.assertFalse(ok)
        self.assertEqual(result.max_gap,14400)

    def test_extra_tail(self):
        ok,_=self.summarize([(0,8001)],8000)
        self.assertFalse(ok)

if __name__=='__main__':
    unittest.main()
