// SPDX-License-Identifier: Apache-2.0
package android.system;

/** Host-test stand-in for the fields HotInboxDelivery reads. */
public final class StructStat {
    public final int st_uid;
    public final int st_gid;
    public final int st_mode;
    public final long st_size;

    public StructStat(int uid, int gid, int mode, long size) { this.st_uid = uid; this.st_gid = gid; this.st_mode = mode; this.st_size = size; }
}
