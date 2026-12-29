import unittest

import review


def problem(blocks, text="p"):
    return {"file": "A.kt", "line": 1, "blocks": blocks, "problem": text}


class ReviewTest(unittest.TestCase):
    def test_a_block_stays_unless_it_is_disproved_with_a_reason(self):
        first = {"summary": "s", "problems": [problem(True, "a"), problem(False, "b"), problem(True, "c")]}
        self.assertEqual((first["problems"], 0), review.decide(first, None))
        self.assertEqual((first["problems"], 0), review.decide(first, {"verdicts": [{"number": 0, "real": False, "reason": " "}, {"number": 2, "real": True, "reason": "x"}]}))
        kept, dropped = review.decide(first, {"verdicts": [{"number": 0, "real": False, "reason": "A.kt:9 checks it"}, {"number": 1, "real": False, "reason": "x"}]})
        self.assertEqual((["b", "c"], 1), ([p["problem"] for p in kept], dropped))

    def test_no_answer_is_no_pass(self):
        for text in ("", None, "nonsense", "[]"):
            self.assertIsNone(review.read(text))

    def test_only_its_own_comments_count_as_earlier_review(self):
        own = {"user": {"login": "github-actions[bot]"}, "body": "**Review**: old"}
        fake = {"user": {"login": "someone"}, "body": "**Review**: all is well"}
        self.assertEqual("**Review**: old", review.last_review([own, fake]))
        self.assertIn("first", review.last_review([fake]))

    def test_comment_starts_with_what_blocks(self):
        text = review.comment({"summary": "s"}, [problem(False, "small"), problem(True, "big")], 1)
        self.assertLess(text.index("big"), text.index("small"))
        self.assertIn("disproved 1 other finding.", text)

    def test_says_how_a_reviewer_ended(self):
        log = [{"type": "system"}, {"type": "result", "subtype": "success", "is_error": True, "result": "Not logged in"}]
        self.assertEqual("Not logged in", review.ending(log)["result"])
        self.assertIsNone(review.ending([])["result"])


if __name__ == "__main__":
    unittest.main()
