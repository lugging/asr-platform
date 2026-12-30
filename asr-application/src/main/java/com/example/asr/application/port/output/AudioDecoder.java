package com.example.asr.application.port.output;

import com.example.asr.core.model.AudioData;
import com.example.asr.core.model.AudioSpec;
import java.io.InputStream;

public interface AudioDecoder {

    AudioData decode(InputStream input, String filename, String contentType, AudioSpec targetSpec);
}
