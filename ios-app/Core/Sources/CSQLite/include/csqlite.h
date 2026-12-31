#ifndef CSQLITE_H
#define CSQLITE_H

#include <sqlite3.h>

static inline sqlite3_destructor_type dorm_sqlite_transient(void) {
  return SQLITE_TRANSIENT;
}

#endif
