package com.hippo.anotherviewer.client;

public class SiteFilter {
    public static SiteFilter getInstance() { return new SiteFilter(); }
    public boolean filterGalleryInfo(com.hippo.anotherviewer.client.data.GalleryInfo gi) { return true; }
    public boolean filterTitle(com.hippo.anotherviewer.client.data.GalleryInfo gi) { return true; }
    public boolean filterUploader(com.hippo.anotherviewer.client.data.GalleryInfo gi) { return true; }
    public boolean filterTag(com.hippo.anotherviewer.client.data.GalleryInfo gi) { return true; }
    public boolean filterTagNamespace(com.hippo.anotherviewer.client.data.GalleryInfo gi) { return true; }
    /**
     * Whether the list API pass must be triggered to attach tags. The WebUI has
     * no local tag filter (every list request goes straight to the upstream
     * parse), so tags would otherwise never be fetched: HTML list results carry
     * none and only the gdata API returns them.
     */
    public boolean needTags() { return true; }
}
