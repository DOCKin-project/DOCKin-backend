package com.DOCKin.global.util;

import java.nio.file.Files;
import java.nio.file.Path;

/** ffmpeg 자리에 세우는 프로그램. 첫 인자로 동작을 고르고 마지막 인자가 출력 파일이다. */
public class FakeFfmpeg {
    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "ok" -> Files.writeString(Path.of(args[args.length - 1]), "wav");
            case "fail" -> System.exit(1);
            case "hang" -> Thread.sleep(30_000);
            default -> System.exit(2);
        }
    }
}
