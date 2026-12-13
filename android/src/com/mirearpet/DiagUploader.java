package com.mirearpet;

import android.content.SharedPreferences;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.util.zip.GZIPOutputStream;

final class DiagUploader {
    // 绑定域名后填入 https://diag.<你的域名>/api/v1/reports
    static final String DEFAULT_UPLOAD_ENDPOINT = "https://diag.7392051.xyz/api/v1/reports";

    static String endpoint(SharedPreferences prefs) {
        return prefs.getString("diag_upload_endpoint", DEFAULT_UPLOAD_ENDPOINT).trim();
    }

    static String upload(String endpoint, JSONObject report) throws Exception {
        byte[] body = report.toString().getBytes("UTF-8");
        if (body.length > 131072) throw new IOException("报告超过 128 KB");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) { gzip.write(body); }
        URL url = new URL(endpoint);
        if (!"https".equals(url.getProtocol())) throw new IOException("上传地址须使用 HTTPS");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(8000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(bytes.size());
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Content-Encoding", "gzip");
            try (OutputStream out = conn.getOutputStream()) { bytes.writeTo(out); }
            int status = conn.getResponseCode();
            if (status != 201) throw new IOException(status == 429 ? "上传次数已达上限，请稍后重试" : "服务返回 " + status);
            try (InputStream in = conn.getInputStream()) {
                bytes.reset();
                for (int c; (c = in.read()) >= 0 && bytes.size() < 4096;) bytes.write(c);
                JSONObject result = new JSONObject(bytes.toString("UTF-8"));
                String code = result.optString("code");
                if (result.optBoolean("ok") && code.matches("RP-[23456789ABCDEFGHJKMNPQRSTUVWXYZ]{6}")) return code;
                throw new IOException("服务返回的诊断码无效");
            }
        } finally { conn.disconnect(); }
    }
}
