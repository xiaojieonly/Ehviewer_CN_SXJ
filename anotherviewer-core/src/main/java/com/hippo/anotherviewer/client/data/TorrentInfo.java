package com.hippo.anotherviewer.client.data;

public class TorrentInfo {
    /** .torrent 下载地址，来自解析器在同一个 form 块里捕获的 href（对齐 app 版 final url）。 */
    public String url;
    public long gid;
    public String token;
    public String posted;
    public String title;
    public String subtitle;
    public int downloads;
    public String size;
    public String hash;

    public TorrentInfo() {}
    public TorrentInfo(String url, String title, String posted) {
        // 原实现接收 url 却未保存，web 侧只能另抽 href 再按序号配对；现在原样带回。
        this.url = url;
        this.title = title;
        this.posted = posted;
    }
}
