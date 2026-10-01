#include "Arduino.h"
#include "../../config.h"
#include "config_store.h"
#include "WiFiClientSecure.h"
#include <ArduinoJson.h>
#include <Update.h>
#include "ota.h"

extern const uint8_t x509_crt_bundle_start[] asm("_binary_x509_crt_bundle_start");
extern const uint8_t x509_crt_bundle_end[]   asm("_binary_x509_crt_bundle_end");

// ─── Helpers ─────────────────────────────────────────────────────────────────

static bool isNewer(const String& remoteTag, const String& localTag) {
  auto parseVer = [](const String& tag, int& maj, int& min, int& pat) {
    String s = tag;
    if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
    int d1 = s.indexOf('.');
    int d2 = (d1 >= 0) ? s.indexOf('.', d1 + 1) : -1;
    maj = s.substring(0, d1 >= 0 ? d1 : s.length()).toInt();
    min = (d1 >= 0) ? s.substring(d1 + 1, d2 >= 0 ? d2 : s.length()).toInt() : 0;
    pat = (d2 >= 0) ? s.substring(d2 + 1).toInt() : 0;
  };
  int rmaj, rmin, rpat, lmaj, lmin, lpat;
  parseVer(remoteTag, rmaj, rmin, rpat);
  parseVer(localTag,  lmaj, lmin, lpat);
  if (rmaj != lmaj) return rmaj > lmaj;
  if (rmin != lmin) return rmin > lmin;
  return rpat > lpat;
}

// ─── otaCheckGithub ──────────────────────────────────────────────────────────
bool otaCheckGithub(String& latestTag, String& assetUrl, size_t& assetSize) {
  const char* host = "api.github.com";
  String path = "/repos/" OTA_GITHUB_OWNER "/" OTA_GITHUB_REPO "/releases/latest";

  WiFiClientSecure client;
  client.setCACertBundle(x509_crt_bundle_start,
                         (size_t)(x509_crt_bundle_end - x509_crt_bundle_start));
  client.setHandshakeTimeout(15);

  if (!client.connect(host, 443, 15000)) {
    Serial.println("[OTA] GitHub connect failed");
    return false;
  }

  String tok = cfg::githubToken();
  String authHeader = (tok.length() > 0) ? "Authorization: Bearer " + tok + "\r\n" : "";

  client.printf(
    "GET %s HTTP/1.1\r\n"
    "Host: %s\r\n"
    "User-Agent: NoteBuddy/" FIRMWARE_VERSION "\r\n"
    "Accept: application/vnd.github+json\r\n"
    "%s"
    "Connection: close\r\n\r\n",
    path.c_str(), host, authHeader.c_str()
  );

  uint32_t deadline = millis() + 15000;
  while (!client.available() && millis() < deadline) delay(20);

  bool inBody = false;
  String body = "";
  while (client.available() || (client.connected() && millis() < deadline)) {
    if (!client.available()) { delay(10); continue; }
    String line = client.readStringUntil('\n');
    if (!inBody) {
      if (line == "\r" || line.length() == 0) inBody = true;
      if (line.startsWith("HTTP/") && line.indexOf(" 200 ") < 0) {
        Serial.printf("[OTA] GitHub API: %s\n", line.c_str());
        client.stop();
        return false;
      }
    } else {
      body += line;
      if (body.length() > 8192) break;
    }
  }
  client.stop();

  if (body.length() == 0) {
    Serial.println("[OTA] empty GitHub response");
    return false;
  }

  DynamicJsonDocument doc(8192);
  if (deserializeJson(doc, body)) {
    Serial.println("[OTA] JSON parse error");
    return false;
  }

  latestTag = doc["tag_name"] | "";
  if (latestTag.length() == 0) {
    Serial.println("[OTA] no tag_name");
    return false;
  }

  assetUrl = "";
  assetSize = 0;
  JsonArray assets = doc["assets"].as<JsonArray>();
  for (JsonObject asset : assets) {
    String name = asset["name"] | "";
    if (name.endsWith(".bin")) {
      assetUrl  = asset["browser_download_url"] | "";
      assetSize = (size_t)(asset["size"] | 0);
      break;
    }
  }

  if (assetUrl.length() == 0 || assetSize == 0) {
    Serial.printf("[OTA] release %s has no sized .bin asset\n", latestTag.c_str());
    return false;
  }

  Serial.printf("[OTA] latest=%s local=%s\n[OTA] asset=%s (%u bytes)\n",
                latestTag.c_str(), FIRMWARE_VERSION, assetUrl.c_str(), (unsigned)assetSize);
  return isNewer(latestTag, FIRMWARE_VERSION);
}

// ─── streamToFlash ───────────────────────────────────────────────────────────
// `totalBytes` is the size reported by the GitHub release asset API. It is both
// the progress denominator and the required byte count before Update.end().
static bool streamToFlash(WiFiClientSecure& client, size_t totalBytes,
                          bool chunked,
                          void (*progressCb)(size_t, size_t),
                          uint32_t timeoutMs = 120000) {
  if (totalBytes == 0) {
    Serial.println("[OTA] asset size is unknown; refusing to flash");
    return false;
  }

  if (!Update.begin(UPDATE_SIZE_UNKNOWN, U_FLASH)) {
    Serial.printf("[OTA] Update.begin failed: %s\n", Update.errorString());
    return false;
  }

  auto fail = [](const char* reason, size_t written, size_t expected) {
    Serial.printf("[OTA] %s: %u / %u bytes\n",
                  reason, (unsigned)written, (unsigned)expected);
    Update.abort();
    return false;
  };

  auto writeBytes = [&](uint8_t* buf, size_t count, size_t& written) {
    if (count == 0 || written + count > totalBytes) {
      Serial.printf("[OTA] invalid body length: %u + %u > %u\n",
                    (unsigned)written, (unsigned)count, (unsigned)totalBytes);
      Update.abort();
      return false;
    }
    if (Update.write(buf, count) != count) {
      Serial.printf("[OTA] write error: %s\n", Update.errorString());
      Update.abort();
      return false;
    }
    written += count;
    if (progressCb) progressCb(written, totalBytes);
    return true;
  };

  uint8_t buf[1024];
  size_t written = 0;
  uint32_t deadline = millis() + timeoutMs;

  if (chunked) {
    // RFC 7230 §4.1: <hex-size>CRLF<data>CRLF ... 0CRLF CRLF.
    while (millis() < deadline && written < totalBytes) {
      while (!client.available() && client.connected() && millis() < deadline) delay(5);
      if (!client.available()) return fail("chunk header timeout", written, totalBytes);

      String sizeLine = client.readStringUntil('\n');
      sizeLine.trim();
      int semi = sizeLine.indexOf(';');
      if (semi >= 0) sizeLine = sizeLine.substring(0, semi);
      if (sizeLine.length() == 0) return fail("empty chunk header", written, totalBytes);

      char* endPtr = nullptr;
      size_t chunkSize = (size_t)strtoul(sizeLine.c_str(), &endPtr, 16);
      if (endPtr == sizeLine.c_str() || *endPtr != '\0') {
        return fail("invalid chunk header", written, totalBytes);
      }
      if (chunkSize == 0) break;
      if (chunkSize > totalBytes - written) {
        return fail("chunk exceeds asset size", written, totalBytes);
      }

      size_t remaining = chunkSize;
      while (remaining > 0 && millis() < deadline) {
        while (!client.available() && client.connected() && millis() < deadline) delay(5);
        if (!client.available()) return fail("chunk body timeout", written, totalBytes);

        size_t toRead = min(remaining, sizeof(buf));
        int n = client.read(buf, toRead);
        if (n <= 0) continue;
        if (!writeBytes(buf, (size_t)n, written)) return false;
        remaining -= (size_t)n;
      }
      if (remaining != 0) return fail("short chunk", written, totalBytes);

      // Consume the CRLF after this chunk body.
      String crlf = client.readStringUntil('\n');
      if (crlf != "\r" && crlf.length() != 0) {
        return fail("missing chunk delimiter", written, totalBytes);
      }
    }
  } else {
    // A plain HTTP body must provide every byte advertised by the release API.
    // Connection closure before that count is an incomplete transfer, never EOF.
    while (written < totalBytes && millis() < deadline) {
      if (!client.available()) {
        if (!client.connected()) break;
        delay(5);
        continue;
      }

      size_t toRead = min(totalBytes - written, sizeof(buf));
      int n = client.read(buf, toRead);
      if (n <= 0) continue;
      if (!writeBytes(buf, (size_t)n, written)) return false;
    }
  }

  if (written != totalBytes) return fail("incomplete download", written, totalBytes);

  Serial.printf("[OTA] written %u bytes\n", (unsigned)written);
  if (!Update.end(true)) {
    Serial.printf("[OTA] Update.end failed: %s\n", Update.errorString());
    Update.abort();
    return false;
  }

  Serial.printf("[OTA] flash complete (%u bytes)\n", (unsigned)written);
  return true;
}

// ─── Single download attempt ─────────────────────────────────────────────────
static bool otaDownloadAndFlashOnce(const String& browserDownloadUrl,
                                    size_t assetSize,
                                    void (*progressCb)(size_t, size_t)) {
  if (!browserDownloadUrl.startsWith("https://")) {
    Serial.println("[OTA] URL must be https");
    return false;
  }
  if (assetSize == 0) {
    Serial.println("[OTA] GitHub asset size is missing");
    return false;
  }

  auto parseUrl = [](const String& url, String& host, String& path) {
    String rest = url.substring(8);
    int slash = rest.indexOf('/');
    host = (slash >= 0) ? rest.substring(0, slash) : rest;
    path = (slash >= 0) ? rest.substring(slash) : "/";
  };

  auto readHeaders = [](WiFiClientSecure& c, int& code, size_t& clen,
                        String& loc, bool& isChunked, uint32_t timeoutMs) {
    uint32_t deadline = millis() + timeoutMs;
    while (!c.available() && c.connected() && millis() < deadline) delay(20);
    while (c.available() || (c.connected() && millis() < deadline)) {
      if (!c.available()) { delay(5); continue; }
      String line = c.readStringUntil('\n');
      line.trim();
      if (line.length() == 0) break;

      if (line.startsWith("HTTP/")) {
        int s1 = line.indexOf(' ');
        int s2 = line.indexOf(' ', s1 + 1);
        code = line.substring(s1 + 1, s2 > 0 ? s2 : line.length()).toInt();
        continue;
      }

      String lower = line;
      lower.toLowerCase();
      if (lower.startsWith("content-length:")) {
        clen = (size_t)line.substring(line.indexOf(':') + 1).toInt();
      } else if (lower.startsWith("location:") && loc.length() == 0) {
        loc = line.substring(line.indexOf(':') + 1);
        loc.trim();
      } else if (lower.startsWith("transfer-encoding:")) {
        String te = line.substring(line.indexOf(':') + 1);
        te.trim();
        te.toLowerCase();
        if (te.indexOf("chunked") >= 0) isChunked = true;
      }
    }
  };

  auto request = [&](WiFiClientSecure& c, const String& host, const String& path) {
    c.printf(
      "GET %s HTTP/1.1\r\n"
      "Host: %s\r\n"
      "User-Agent: NoteBuddy/" FIRMWARE_VERSION "\r\n"
      "Accept: application/octet-stream\r\n"
      "Connection: close\r\n\r\n",
      path.c_str(), host.c_str()
    );
  };

  String host, path;
  parseUrl(browserDownloadUrl, host, path);

  WiFiClientSecure client;
  client.setCACertBundle(x509_crt_bundle_start,
                         (size_t)(x509_crt_bundle_end - x509_crt_bundle_start));
  client.setHandshakeTimeout(20);

  Serial.printf("[OTA] connecting to %s\n", host.c_str());
  if (!client.connect(host.c_str(), 443, 20000)) {
    Serial.printf("[OTA] connect failed: %s\n", host.c_str());
    return false;
  }
  request(client, host, path);

  int httpCode = 0;
  size_t contentLength = 0;
  String location;
  bool isChunked = false;
  readHeaders(client, httpCode, contentLength, location, isChunked, 20000);
  Serial.printf("[OTA] HTTP %d  content-length=%u  asset-size=%u  chunked=%d\n",
                httpCode, (unsigned)contentLength, (unsigned)assetSize, (int)isChunked);

  if (httpCode >= 300 && httpCode < 400) {
    client.stop();
    if (location.length() == 0) {
      Serial.println("[OTA] redirect with no Location");
      return false;
    }
    if (!location.startsWith("https://")) {
      Serial.println("[OTA] non-HTTPS redirect");
      return false;
    }

    String redirectHost, redirectPath;
    parseUrl(location, redirectHost, redirectPath);
    Serial.printf("[OTA] following redirect to: %s\n", redirectHost.c_str());

    WiFiClientSecure cdnClient;
    cdnClient.setCACertBundle(x509_crt_bundle_start,
                              (size_t)(x509_crt_bundle_end - x509_crt_bundle_start));
    cdnClient.setHandshakeTimeout(20);
    if (!cdnClient.connect(redirectHost.c_str(), 443, 20000)) {
      Serial.printf("[OTA] redirect connect failed: %s\n", redirectHost.c_str());
      return false;
    }
    request(cdnClient, redirectHost, redirectPath);

    httpCode = 0;
    contentLength = 0;
    location = "";
    isChunked = false;
    readHeaders(cdnClient, httpCode, contentLength, location, isChunked, 20000);
    Serial.printf("[OTA] CDN HTTP %d  size=%u  asset-size=%u  chunked=%d\n",
                  httpCode, (unsigned)contentLength, (unsigned)assetSize, (int)isChunked);

    if (httpCode != 200) {
      Serial.printf("[OTA] CDN error %d\n", httpCode);
      cdnClient.stop();
      return false;
    }
    if (!isChunked && contentLength != 0 && contentLength != assetSize) {
      Serial.printf("[OTA] CDN size mismatch: header=%u asset=%u\n",
                    (unsigned)contentLength, (unsigned)assetSize);
      cdnClient.stop();
      return false;
    }

    bool ok = streamToFlash(cdnClient, assetSize, isChunked, progressCb);
    cdnClient.stop();
    return ok;
  }

  if (httpCode != 200) {
    Serial.printf("[OTA] unexpected HTTP %d\n", httpCode);
    client.stop();
    return false;
  }
  if (!isChunked && contentLength != 0 && contentLength != assetSize) {
    Serial.printf("[OTA] size mismatch: header=%u asset=%u\n",
                  (unsigned)contentLength, (unsigned)assetSize);
    client.stop();
    return false;
  }

  bool ok = streamToFlash(client, assetSize, isChunked, progressCb);
  client.stop();
  return ok;
}

// ─── otaDownloadAndFlash ─────────────────────────────────────────────────────
bool otaDownloadAndFlash(const String& browserDownloadUrl,
                         size_t assetSize,
                         void (*progressCb)(size_t, size_t)) {
  constexpr int MAX_ATTEMPTS = 3;

  for (int attempt = 1; attempt <= MAX_ATTEMPTS; ++attempt) {
    Serial.printf("[OTA] download attempt %d/%d\n", attempt, MAX_ATTEMPTS);
    if (otaDownloadAndFlashOnce(browserDownloadUrl, assetSize, progressCb)) {
      return true;
    }
    if (attempt < MAX_ATTEMPTS) {
      Serial.println("[OTA] retrying failed download");
      delay(1500);
    }
  }

  Serial.println("[OTA] all download attempts failed");
  return false;
}
