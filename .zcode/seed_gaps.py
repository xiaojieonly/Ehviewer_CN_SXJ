import sqlite3, time

db = r'C:\Users\PegionFish\tmp\av-meta-run\anotherviewer.db'
c = sqlite3.connect(db, timeout=30)
now = int(time.time() * 1000)

rows = [
    # masked title, everything else empty → repair must overwrite title, fill all, write tags
    dict(gid=4380925, token='fc76d744e2', title='#4380925', title_jpn=None, uploader=None,
         category=0, pages=0, simple_tags=None, posted=None, rating=0.0, state=3, done=0, total=0),
    # real JP title + title_jpn == title (duplicate) → title kept, title_jpn replaced
    dict(gid=4380924, token='9963f0f2cb', title='[ErikShizuku] Testarossa 1 [77 pics]',
         title_jpn='[ErikShizuku] Testarossa 1 [77 pics]', uploader=None, category=0, pages=0,
         simple_tags=None, posted=None, rating=0.0, state=3, done=0, total=0),
    # stale token → keyRejected
    dict(gid=4380860, token='deadbeef00', title='stale token row', title_jpn=None, uploader=None,
         category=0, pages=0, simple_tags=None, posted=None, rating=0.0, state=3, done=0, total=0),
]

for i, r in enumerate(rows):
    c.execute(
        """insert into download_info
           (gid, token, title, title_jpn, uploader, category, pages, simple_tags, posted, rating,
            rated, state, done, total, deleted, label, last_modified, time, favorite_slot,
            span_group_index, span_index, span_size, thumb_width, thumb_height, legacy)
           values (?,?,?,?,?,?,?,?,?,?,0,?,?,?,0,0,?,?, -2, 0, 0, 1, 0, 0, 0)""",
        (r['gid'], r['token'], r['title'], r['title_jpn'], r['uploader'], r['category'], r['pages'],
         r['simple_tags'], r['posted'], r['rating'], r['state'], r['done'], r['total'],
         now + i, now),
    )

c.execute(
    """insert into history_info
       (gid, token, title, title_jpn, uploader, category, pages, simple_tags, posted, rating,
        rated, deleted, last_modified, mode, page, time, favorite_slot,
        span_group_index, span_index, span_size, thumb_width, thumb_height)
       values (?,?,?,?,?,?,?,?,?,?,0,0,?,0,0,?, -2, 0, 0, 1, 0, 0)""",
    (4380925, 'fc76d744e2', '#4380925', None, None, 0, 0, None, None, 0.0, now, now),
)
c.commit()
print("inserted", c.execute("select count(*) from download_info").fetchone()[0], "downloads,",
      c.execute("select count(*) from history_info").fetchone()[0], "history")


