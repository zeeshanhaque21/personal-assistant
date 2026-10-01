// Host stand-in for SD_MMC: note bodies come from the simulator's fake data.
#pragma once
#include "Arduino.h"

class File {
 public:
  File() = default;
  explicit File(const std::string& body) : body_(body), ok_(true) {}
  explicit operator bool() const { return ok_; }
  int read(uint8_t* buf, size_t n) {
    size_t k = std::min(n, body_.size() - pos_);
    memcpy(buf, body_.data() + pos_, k);
    pos_ += k;
    return (int)k;
  }
  int read() { return pos_ < body_.size() ? (unsigned char)body_[pos_++] : -1; }
  int available() const { return (int)(body_.size() - pos_); }
  void close() {}

 private:
  std::string body_;
  size_t pos_ = 0;
  bool ok_ = false;
};

class SDMMCFS {
 public:
  File open(const char* path);
};
extern SDMMCFS SD_MMC;
