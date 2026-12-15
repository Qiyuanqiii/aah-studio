package dev.aah.lab;

import android.os.Bundle;

interface IShizukuFilesService {
    int authorize(IBinder client, IBinder server) = 1;
    String[] list(String packageName, String relativePath) = 2;
    Bundle read(String packageName, String relativePath) = 3;
    String create(String packageName, String relativePath, String content) = 4;
    Bundle replace(String packageName, String relativePath, long device, long inode, String previous, String content) = 5;
    String sha256(String packageName, String relativePath) = 6;
    oneway void cancel() = 7;
    Bundle logs(String packageName, int pid, int maxLines, int maxBytes) = 8;

    // Transaction ID reserved by Shizuku for UserService teardown.
    oneway void destroy() = 16777114;
}
