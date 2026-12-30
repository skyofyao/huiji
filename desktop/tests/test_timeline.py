"""Saved recording offsets, including pause-aware Android capture, drive photos."""
import copy
import unittest

from huiji.timeline import slide_at


class TimelineTests(unittest.TestCase):
    def setUp(self):
        self.rows = [
            {"id":"A-first","talkId":"talk","recordingId":"A","audioOffsetMs":1200,
             "order":1,"capturedAt":"2030-01-01T00:00:00Z"},
            {"id":"A-later","talkId":"talk","recordingId":"A","audioOffsetMs":2800,
             "order":2,"capturedAt":"2020-01-01T00:00:00Z"},
            {"id":"B-first","talkId":"talk","recordingId":"B","audioOffsetMs":0,"order":3},
            {"id":"unlinked","talkId":"talk","recordingId":None,"audioOffsetMs":None,"order":4},
        ]

    def test_no_invented_image_before_saved_first_capture_offset(self):
        self.assertIsNone(slide_at(self.rows,"A",1199,"talk"))
        self.assertEqual(slide_at(self.rows,"A",1200,"talk")["id"],"A-first")

    def test_latest_audio_offset_wins_independently_of_wall_clock_or_array_order(self):
        before = copy.deepcopy(self.rows)
        for rows in (self.rows,list(reversed(self.rows))):
            self.assertEqual(slide_at(rows,"A",3000,"talk")["id"],"A-later")
        self.assertEqual(before,self.rows)

    def test_multiple_recordings_never_share_pages(self):
        self.assertEqual(slide_at(self.rows,"B",3000,"talk")["id"],"B-first")
        self.assertIsNone(slide_at(self.rows,"C",3000,"talk"))

    def test_unassociated_photos_are_never_silently_assigned(self):
        self.assertIsNone(slide_at(self.rows,None,3000,"talk"))
        self.rows.append({"id":"unlinked-offset","talkId":"talk","recordingId":None,
                          "audioOffsetMs":1500,"order":9})
        self.assertEqual(slide_at(self.rows,"A",2000,"talk")["id"],"A-first")

    def test_report_scope_excludes_other_talk_with_same_recording_id(self):
        self.rows.append({"id":"other-talk","talkId":"other","recordingId":"A",
                          "audioOffsetMs":1900,"order":8})
        self.assertEqual(slide_at(self.rows,"A",2000,"talk")["id"],"A-first")
        self.assertEqual(slide_at(self.rows,"A",2000,"other")["id"],"other-talk")

    def test_same_offset_uses_page_order_and_stable_id_tiebreak(self):
        self.rows.extend({"id":sid,"talkId":"talk","recordingId":"A","audioOffsetMs":1200,"order":order}
                         for sid,order in (("order-0",0),("order-8-a",8),("order-8-z",8)))
        self.assertEqual(slide_at(self.rows,"A",1200,"talk")["id"],"order-8-z")

    def test_malformed_positions_and_offsets_are_not_associated(self):
        for position in (None,"1200",float("nan"),float("inf"),-1):
            self.assertIsNone(slide_at(self.rows,"A",position,"talk"))
        invalid = [{"id":str(value),"talkId":"talk","recordingId":"A","audioOffsetMs":value,"order":0}
                   for value in (True,False,None,"100",-1,float("nan"),float("inf"))]
        self.assertIsNone(slide_at(invalid,"A",4000,"talk"))


if __name__ == "__main__":
    unittest.main()
