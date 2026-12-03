package com.kamerapro.app;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/** Menggabungkan JPEG + klip MP4 menjadi Motion Photo (format Google Foto). */
public class MotionPhoto {

    public static void build(File jpeg, File mp4, long presentationUs, File out) throws IOException {
        byte[] j = readAll(jpeg);
        if (j.length < 4 || (j[0] & 0xFF) != 0xFF || (j[1] & 0xFF) != 0xD8) {
            throw new IOException("JPEG tidak valid");
        }
        long vlen = mp4.length();

        String xmp =
                "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\" x:xmptk=\"KameraPro\">"
                        + "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">"
                        + "<rdf:Description rdf:about=\"\""
                        + " xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\""
                        + " xmlns:Container=\"http://ns.google.com/photos/1.0/container/\""
                        + " xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\""
                        + " GCamera:MotionPhoto=\"1\""
                        + " GCamera:MotionPhotoVersion=\"1\""
                        + " GCamera:MotionPhotoPresentationTimestampUs=\"" + presentationUs + "\""
                        + " GCamera:MicroVideo=\"1\""
                        + " GCamera:MicroVideoVersion=\"1\""
                        + " GCamera:MicroVideoOffset=\"" + vlen + "\""
                        + " GCamera:MicroVideoPresentationTimestampUs=\"" + presentationUs + "\">"
                        + "<Container:Directory><rdf:Seq>"
                        + "<rdf:li rdf:parseType=\"Resource\"><Container:Item"
                        + " Item:Mime=\"image/jpeg\" Item:Semantic=\"Primary\""
                        + " Item:Length=\"0\" Item:Padding=\"0\"/></rdf:li>"
                        + "<rdf:li rdf:parseType=\"Resource\"><Container:Item"
                        + " Item:Mime=\"video/mp4\" Item:Semantic=\"MotionPhoto\""
                        + " Item:Length=\"" + vlen + "\" Item:Padding=\"0\"/></rdf:li>"
                        + "</rdf:Seq></Container:Directory>"
                        + "</rdf:Description></rdf:RDF></x:xmpmeta>";

        byte[] ns = "http://ns.adobe.com/xap/1.0/".getBytes(StandardCharsets.US_ASCII);
        byte[] xmpBytes = xmp.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream seg = new ByteArrayOutputStream();
        seg.write(ns);
        seg.write(0);
        seg.write(xmpBytes);
        byte[] payload = seg.toByteArray();
        int segLen = payload.length + 2;
        if (segLen > 65535) throw new IOException("XMP terlalu besar");

        // sisipkan setelah segmen APP0/EXIF yang sudah ada
        int pos = 2;
        while (pos + 4 <= j.length && (j[pos] & 0xFF) == 0xFF) {
            int marker = j[pos + 1] & 0xFF;
            boolean skip = false;
            if (marker == 0xE0) {
                skip = true;
            } else if (marker == 0xE1 && pos + 10 <= j.length
                    && j[pos + 4] == 'E' && j[pos + 5] == 'x' && j[pos + 6] == 'i' && j[pos + 7] == 'f') {
                skip = true;
            }
            if (!skip) break;
            int len = ((j[pos + 2] & 0xFF) << 8) | (j[pos + 3] & 0xFF);
            pos += 2 + len;
        }
        if (pos > j.length) pos = 2;

        try (OutputStream os = new BufferedOutputStream(new FileOutputStream(out))) {
            os.write(j, 0, pos);
            os.write(0xFF);
            os.write(0xE1);
            os.write((segLen >> 8) & 0xFF);
            os.write(segLen & 0xFF);
            os.write(payload);
            os.write(j, pos, j.length - pos);
            try (InputStream is = new FileInputStream(mp4)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
            }
        }
    }

    private static byte[] readAll(File f) throws IOException {
        try (InputStream is = new FileInputStream(f)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        }
    }
            }
