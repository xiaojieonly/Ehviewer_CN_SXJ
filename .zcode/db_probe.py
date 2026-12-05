import sqlite3

c = sqlite3.connect(r'C:\Users\PegionFish\tmp\av-meta-run\anotherviewer.db')
for r in c.execute("select gid, title, title_jpn, uploader, category, pages, simple_tags, posted, rating from download_info order by gid"):
    print("DL", r)
for r in c.execute("select gid, title, title_jpn, uploader, category, pages from history_info"):
    print("HI", r)
print("tags:", list(c.execute("select gid, tag_namespace, tag from gallery_tags limit 5")),
      "count=", c.execute("select count(*) from gallery_tags").fetchone()[0])
