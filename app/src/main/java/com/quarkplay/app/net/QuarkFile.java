package com.quarkplay.app.net;

/** 夸克网盘文件条目。 */
public class QuarkFile {
    public String fid;
    public String name;
    public long size;
    public boolean dir;
    public String pdirFid;
    public long updatedAt;
    public boolean isVideo;
    /** 列表接口返回的缩略图地址（已规范为 https，空串表示无图）。 */
    public String thumbnail = "";

    public boolean video() { return isVideo; }
}
