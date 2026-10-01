#pragma once
#include <Arduino.h>

void   loadIndex();
void   saveIndex();
void   addToIndex(int num, const char* tag, bool hasText);
void   updateIndexHasText(int num);
void   deleteNote(int num);
int    deleteAllNotes(bool alsoVault = false);   // wipe all notes off SD; alsoVault also queues vault deletes. returns count
void   saveTag(int num, const char* tag);
void   indexNewNote(int num);   // index a finished recording, tagged "Untagged"

void   loadTags();
void   saveTagsToFile();
void   createDefaultTags();
bool   addCustomTag(const char* newTag);
bool   deleteTag(const char* tagName);
bool   tagHasNotes(const char* tag);
void   replaceTagOnNotes(const char* oldTag, const char* newTag);

String noteMetaPath(int num);
String readNoteMetaValue(int num, const char* key);
void   writeNoteMeta(int num, const char* tag);
bool   noteObsidianPushed(int num);
void   markNoteObsidianPushed(int num, bool pushed);

// Phone-link ack state (spec v1): persisted in the note .meta file.
bool   noteTransferred(int num);
void   markNoteTransferred(int num, const char* title);   // title optional (nullptr)
String notePhoneTitle(int num);

// Vault identity: each note is pushed under a unique, never-reused filename stem
// keyed on its creation date+time, so two notes can share a title yet link
// separately and a reused note number can never re-link to a deleted note.
String noteUid(int num);                                            // vault filename stem (no .md)
String noteTitle(int num);                                          // AI title frozen at push (for [[uid|title]] display)
void   freezeVaultMeta(int num, const String& uid, const String& title);

String noteCreatedUtc(int num);
String utcToLocalDeviceLabel(const String& utcIso);
String noteCreatedDeviceLabel(int num);
String currentUtcIso();

// Phone-link: recording start as UTC unix seconds (0 if RTC never set), the note
// WAV path and its exact byte size (for the HTTP Content-Length and bytes field).
uint32_t noteCreatedUnix(int num);
String   noteWavPath(int num);
size_t   noteWavBytes(int num);

String notePreviewText(int num, size_t maxLen = 90);
String noteTickerText(int idx);
bool   activeTickerNeedsScroll(int cursor);
void   drawTickerText(int x, int y, int maxW, const String& rawText, bool active, uint8_t color);

int  filteredCount();
int  noteAtFilteredIndex(int visIdx);
