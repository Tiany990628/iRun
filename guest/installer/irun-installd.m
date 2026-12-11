// SPDX-License-Identifier: GPL-3.0-or-later

// The app installer: puts the apps the Android side unpacked from IPA files into iOS.
//
// The app (app/src/.../Installer.java) unpacks an IPA's Payload/ into the inbox,
// /private/var/mobile/Media/iRunInbox/NAME (as NAME.part, renamed when whole), then writes
// a byte to the FIFO .wake there. This daemon waits on that FIFO and installs every whole
// entry of the inbox, oldest first; also when it starts, for what came while iOS was not
// running. An entry is gone afterwards; an app that cannot be installed is said in an alert.
//
// It also delivers files: any other file the Android side shares with iRun goes into a
// second inbox, /private/var/mobile/Media/iRunFiles/NAME (the same wake), and this daemon
// moves it into the Files app's Downloads folder (/var/mobile/Library/Downloads), so it
// shows in Files > On My iPhone > Downloads. A name already there gets " (2)", " (3)",
// ..., as the Finder does.
//
// How an app is installed: iOS 27's LaunchServices registers apps only for installd, and
// installd checks the signature an app came with (an IPA's own, or none, does not pass).
// What does: the bundle goes into a bundle container of containermanagerd's, the app gets
// its data container, and just this app is registered with LaunchServices
// (registerApplicationDictionary:, as uicache does for a sideloaded app). A rebuild of
// LaunchServices' database is the fallback: it asks installd what is installed, which
// reports the bundles of its containers, ours too, and they are registered as user apps.
// Apps encrypted by the App Store (FairPlay) are refused: nothing here can decrypt them.
//
// It also tells the app when the Home Screen is up (SpringBoard has finished starting, its
// Apple logo boot screen gone): it writes kHomeReady, which the app watches (HomeReady.java)
// to end its boot animation. The app removes the file before it boots iOS.
#import <CoreFoundation/CoreFoundation.h>
#import <Foundation/Foundation.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <mach-o/fat.h>
#include <mach-o/loader.h>
#include <notify.h>
#include <sys/stat.h>
#include <unistd.h>

@interface LSApplicationWorkspace : NSObject
+ (instancetype)defaultWorkspace;
- (BOOL)_LSPrivateRebuildApplicationDatabasesForSystemApps:(BOOL)system internal:(BOOL)internal user:(BOOL)user;
- (BOOL)registerApplicationDictionary:(id)application;
- (BOOL)applicationIsInstalled:(NSString*)bundleID;
@end

@interface MCMContainer : NSObject
+ (instancetype)containerWithIdentifier:(NSString*)ident createIfNecessary:(BOOL)create existed:(BOOL*)existed error:(NSError**)error;
@property(readonly) NSURL* url;
@end

// CFUserNotification is marked unavailable on iOS in the SDK's headers; iOS's CoreFoundation
// has it (SpringBoard shows the alerts): the same symbol under a name of our own.
extern SInt32 displayNotice(CFTimeInterval timeout, CFOptionFlags flags, CFURLRef iconURL,
                                                  CFURLRef soundURL, CFURLRef localizationURL, CFStringRef alertHeader,
                                                  CFStringRef alertMessage, CFStringRef defaultButtonTitle)
    __asm__("_CFUserNotificationDisplayNotice");

static NSString* const kInbox = @"/private/var/mobile/Media/iRunInbox";
static NSString* const kFilesInbox = @"/private/var/mobile/Media/iRunFiles";
static NSString* const kDownloads = @"/private/var/mobile/Library/Downloads";
// (Not in /var/run, which the boot makes anew: the app watches the directory.)
static const char kHomeReady[] = "/private/var/irun/home-ready";

// kHomeReady once SpringBoard says it has finished starting (written whole: the app sees it
// appear by its name).
static void watchHome(void) {
  static int token;
  notify_register_dispatch("com.apple.springboard.finishedstartup", &token,
                           dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(int t) {
    (void)t;
    mkdir("/private/var/irun", 0755);
    char part[sizeof kHomeReady + 5];
    snprintf(part, sizeof part, "%s.part", kHomeReady);
    int fd = open(part, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    bool written = fd >= 0 && write(fd, "1\n", 2) == 2;
    if (fd >= 0 && close(fd) != 0) written = false;
    if (!written || rename(part, kHomeReady) != 0)
      NSLog(@"%s: %s", kHomeReady, strerror(errno));
    else
      NSLog(@"the Home Screen is up");
  });
}

// An alert on the iOS screen (it does not wait for the OK).
static void alert(NSString* title, NSString* message) {
  NSLog(@"%@: %@", title, message);
  displayNotice(0, 0 /* plain alert */, NULL, NULL, NULL, (__bridge CFStringRef)title,
                                  (__bridge CFStringRef)message, CFSTR("OK"));
}

// What is wrong with the app's executable, or nil: no 64-bit ARM code, or code the App
// Store encrypted (LC_ENCRYPTION_INFO_64 with a cryptid).
static NSString* executableProblem(NSString* path) {
  NSData* d = [NSData dataWithContentsOfFile:path options:NSDataReadingMappedIfSafe error:nil];
  if (d.length < sizeof(struct mach_header_64)) return @"Its executable is missing.";
  const uint8_t* base = (const uint8_t*)d.bytes;
  NSMutableArray<NSNumber*>* slices = [NSMutableArray array];  // offsets of arm64 Mach-Os
  uint32_t magic = *(const uint32_t*)base;
  if (magic == FAT_CIGAM) {
    uint32_t n = OSSwapBigToHostInt32(((const struct fat_header*)base)->nfat_arch);
    const struct fat_arch* a = (const struct fat_arch*)(base + sizeof(struct fat_header));
    for (uint32_t i = 0; i < n && (const uint8_t*)(a + i + 1) <= base + d.length; ++i)
      if ((cpu_type_t)OSSwapBigToHostInt32(a[i].cputype) == CPU_TYPE_ARM64) [slices addObject:@(OSSwapBigToHostInt32(a[i].offset))];
  } else if (magic == MH_MAGIC_64 && ((const struct mach_header_64*)base)->cputype == CPU_TYPE_ARM64) {
    [slices addObject:@0];
  }
  if (!slices.count) return @"It has no 64-bit ARM code.";
  for (NSNumber* o in slices) {
    uint64_t at = o.unsignedLongLongValue;
    if (at + sizeof(struct mach_header_64) > d.length) return @"Its executable is cut short.";
    const struct mach_header_64* mh = (const struct mach_header_64*)(base + at);
    uint64_t end = at + sizeof *mh + mh->sizeofcmds;
    if (end > d.length) return @"Its executable is cut short.";
    at += sizeof *mh;
    for (uint32_t i = 0; i < mh->ncmds && at + sizeof(struct encryption_info_command_64) <= end; ++i) {
      const struct load_command* lc = (const struct load_command*)(base + at);
      if (lc->cmdsize < sizeof *lc) break;
      if (lc->cmd == LC_ENCRYPTION_INFO_64 && ((const struct encryption_info_command_64*)lc)->cryptid)
        return @"It is encrypted by the App Store. Only decrypted IPA files can be installed.";
      at += lc->cmdsize;
    }
  }
  return nil;
}

static NSURL* container(NSString* cls, NSString* bundleID, NSError** err) {
  BOOL existed = NO;
  return [[NSClassFromString(cls) containerWithIdentifier:bundleID createIfNecessary:YES existed:&existed error:err] url];
}

// Registers just this app with LaunchServices, the way uicache registers a
// sideloaded app (registerApplicationDictionary:), instead of rebuilding the
// whole database. Returns NO when LS does not have the call, the dictionary
// is not accepted, or a plug-in cannot be described: the caller then falls
// back to the full rebuild.
static BOOL registerApp(NSString* appPath, NSString* bundleID, NSURL* dataContainer) {
  LSApplicationWorkspace* ws = [NSClassFromString(@"LSApplicationWorkspace") defaultWorkspace];
  if (![ws respondsToSelector:@selector(registerApplicationDictionary:)]) return NO;
  NSMutableDictionary* dict = [NSMutableDictionary dictionaryWithObjectsAndKeys:
      @"User", @"ApplicationType",
      @YES, @"BundleNameIsLocalized",
      bundleID, @"CFBundleIdentifier",
      @NO, @"CompatibilityState",
      @YES, @"IsDeletable",
      appPath, @"Path",
      dataContainer.path, @"Container",
      [NSMutableDictionary dictionary], @"_LSBundlePlugins",
      nil];
  // Plug-ins, if any, each get their plug-in data container (uicache does
  // the same); a plug-in that cannot be described abandons the fast path.
  NSFileManager* fm = NSFileManager.defaultManager;
  NSString* pluginsPath = [appPath stringByAppendingPathComponent:@"PlugIns"];
  for (NSString* plugin in [fm contentsOfDirectoryAtPath:pluginsPath error:nil]) {
    NSString* pluginPath = [pluginsPath stringByAppendingPathComponent:plugin];
    NSString* pluginID = [[NSDictionary dictionaryWithContentsOfFile:[pluginPath stringByAppendingPathComponent:@"Info.plist"]] objectForKey:@"CFBundleIdentifier"];
    if (!pluginID) return NO;
    NSURL* pluginContainer = container(@"MCMPluginKitPluginDataContainer", pluginID, NULL);
    if (!pluginContainer) return NO;
    dict[@"_LSBundlePlugins"][pluginID] = [NSDictionary dictionaryWithObjectsAndKeys:
        @"PluginKitPlugin", @"ApplicationType",
        @YES, @"BundleNameIsLocalized",
        pluginID, @"CFBundleIdentifier",
        @NO, @"CompatibilityState",
        pluginContainer.path, @"Container",
        pluginPath, @"Path",
        bundleID, @"PluginOwnerBundleID",
        nil];
  }
  return [ws registerApplicationDictionary:dict];
}

// Installs the entry (a directory with Payload/X.app). Returns why not, or nil when it did.
static NSString* installEntry(NSString* entry, NSString** name) {
  NSFileManager* fm = NSFileManager.defaultManager;
  NSString* payload = [entry stringByAppendingPathComponent:@"Payload"];
  NSArray* apps = [[fm contentsOfDirectoryAtPath:payload error:nil]
      filteredArrayUsingPredicate:[NSPredicate predicateWithFormat:@"pathExtension == 'app'"]];
  if (apps.count != 1) return @"The IPA file does not have one app in it.";
  NSString* app = [payload stringByAppendingPathComponent:apps[0]];
  *name = [apps[0] stringByDeletingPathExtension];
  NSDictionary* info = [NSDictionary dictionaryWithContentsOfFile:[app stringByAppendingPathComponent:@"Info.plist"]];
  NSString* bundleID = info[@"CFBundleIdentifier"], *exe = info[@"CFBundleExecutable"];
  if (![bundleID isKindOfClass:NSString.class] || ![exe isKindOfClass:NSString.class])
    return @"Its Info.plist has no bundle identifier or executable.";
  id shown = info[@"CFBundleDisplayName"] ?: info[@"CFBundleName"];
  if ([shown isKindOfClass:NSString.class]) *name = shown;
  NSString* problem = executableProblem([app stringByAppendingPathComponent:exe]);
  if (problem) return problem;
  // What the Android side wrote is rw for its owner only: as an install leaves it.
  // The walk is parallel: each chmod is its own syscall and they are independent.
  chmod(app.fileSystemRepresentation, 0755);
  NSArray<NSString*>* rels = [[fm enumeratorAtPath:app] allObjects];
  dispatch_apply(rels.count, dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^(size_t i) {
    chmod([app stringByAppendingPathComponent:rels[i]].fileSystemRepresentation, 0755);
  });

  NSError* err = nil;
  NSURL* bundle = container(@"MCMAppContainer", bundleID, &err);
  NSURL* data = container(@"MCMAppDataContainer", bundleID, &err);
  if (!bundle || !data)
    return [NSString stringWithFormat:@"No container for it: %@", err.localizedDescription];
  for (NSString* old in [fm contentsOfDirectoryAtPath:bundle.path error:nil])  // an update: its data stays
    if ([old.pathExtension isEqualToString:@"app"]) [fm removeItemAtPath:[bundle.path stringByAppendingPathComponent:old] error:nil];
  NSString* installed = [bundle.path stringByAppendingPathComponent:apps[0]];
  if (![fm moveItemAtPath:app toPath:installed error:&err])
    return err.localizedDescription;

  LSApplicationWorkspace* ws = [NSClassFromString(@"LSApplicationWorkspace") defaultWorkspace];
  NSDate* t0 = [NSDate date];
  // Registering just this app is the fast path (uicache does the same with
  // registerApplicationDictionary:); the full rebuild is the fallback when LS
  // does not have the call, refuses the dictionary, or does not show it
  // installed afterwards.
  if ([ws respondsToSelector:@selector(registerApplicationDictionary:)]
      && registerApp(installed, bundleID, data)
      && [ws applicationIsInstalled:bundleID]) {
    NSLog(@"%@ installed, registered in %.1f s (no LaunchServices rebuild)", bundleID, -t0.timeIntervalSinceNow);
  } else {
    [ws _LSPrivateRebuildApplicationDatabasesForSystemApps:YES internal:NO user:NO];
    NSLog(@"%@ installed, LaunchServices rebuilt in %.1f s", bundleID, -t0.timeIntervalSinceNow);
  }
  return [ws applicationIsInstalled:bundleID] ? nil : @"LaunchServices did not register it.";
}

// Moves the entry (a file the Android side put in the files inbox) into the Files app's
// Downloads folder, under its own name: the inbox name starts with the time it was sent
// (yyyyMMdd-HHmmss-SSS-, 20 characters), which is stripped. Returns why not, or nil when
// it did. The file is readable by mobile (the daemon runs as root).
static NSString* deliverEntry(NSString* entry, NSString** name) {
  NSFileManager* fm = NSFileManager.defaultManager;
  BOOL isDir = NO;
  if (![fm fileExistsAtPath:entry isDirectory:&isDir] || isDir)
    return @"It is a folder, not a file.";
  NSString* base = entry.lastPathComponent;
  if (base.length > 20 && [base characterAtIndex:19] == '-') base = [base substringFromIndex:20];
  *name = base;
  NSError* err = nil;
  if (![fm createDirectoryAtPath:kDownloads withIntermediateDirectories:YES
                      attributes:@{NSFilePosixPermissions: @0755} error:&err])
    return err.localizedDescription;
  NSString* stem = base.stringByDeletingPathExtension, *ext = base.pathExtension;
  NSString* dest = [kDownloads stringByAppendingPathComponent:base];
  for (NSUInteger n = 2; [fm fileExistsAtPath:dest]; ++n) {
    NSString* numbered = ext.length ? [NSString stringWithFormat:@"%@ (%lu).%@", stem, (unsigned long)n, ext]
                                    : [NSString stringWithFormat:@"%@ (%lu)", stem, (unsigned long)n];
    dest = [kDownloads stringByAppendingPathComponent:numbered];
  }
  if (![fm moveItemAtPath:entry toPath:dest error:&err]) return err.localizedDescription;
  chmod(dest.fileSystemRepresentation, 0644);
  return nil;
}

// Installs every whole entry of the inbox, oldest first (names start with the time).
static void scan(void) {
  NSFileManager* fm = NSFileManager.defaultManager;
  NSArray* names = [[fm contentsOfDirectoryAtPath:kInbox error:nil] sortedArrayUsingSelector:@selector(compare:)];
  for (NSString* n in names) {
    if ([n hasPrefix:@"."] || [n hasSuffix:@".part"]) continue;
    @autoreleasepool {
      NSString* entry = [kInbox stringByAppendingPathComponent:n], *name = n;
      NSString* why = installEntry(entry, &name);
      [fm removeItemAtPath:entry error:nil];
      if (why) alert([NSString stringWithFormat:@"Cannot install “%@”", name], why);
    }
  }
  // And every whole file of the files inbox, into the Files app's Downloads folder.
  names = [[fm contentsOfDirectoryAtPath:kFilesInbox error:nil] sortedArrayUsingSelector:@selector(compare:)];
  for (NSString* n in names) {
    if ([n hasPrefix:@"."] || [n hasSuffix:@".part"]) continue;
    @autoreleasepool {
      NSString* entry = [kFilesInbox stringByAppendingPathComponent:n], *name = n;
      NSString* why = deliverEntry(entry, &name);
      [fm removeItemAtPath:entry error:nil];
      if (why) alert([NSString stringWithFormat:@"Cannot save “%@”", name], why);
    }
  }
}

int main(void) {
  @autoreleasepool {
    watchHome();  // first: SpringBoard may finish while the inbox is scanned
    dlopen("/System/Library/PrivateFrameworks/MobileContainerManager.framework/MobileContainerManager", RTLD_NOW);
    [NSFileManager.defaultManager createDirectoryAtPath:kInbox withIntermediateDirectories:YES attributes:nil error:nil];
    [NSFileManager.defaultManager createDirectoryAtPath:kFilesInbox withIntermediateDirectories:YES attributes:nil error:nil];
    NSString* wake = [kInbox stringByAppendingPathComponent:@".wake"];
    struct stat st;
    if (lstat(wake.fileSystemRepresentation, &st) != 0 || !S_ISFIFO(st.st_mode)) {
      unlink(wake.fileSystemRepresentation);
      mkfifo(wake.fileSystemRepresentation, 0666);
    }
    // Read and write: there is always a writer (this), so a read waits instead of ending.
    int fd = open(wake.fileSystemRepresentation, O_RDWR | O_CLOEXEC);
    if (fd < 0) NSLog(@"%@: %s; looking every 10 s", wake, strerror(errno));
    while (true) {
      scan();
      char buf[64];
      if (fd < 0) sleep(10);
      else if (read(fd, buf, sizeof buf) < 0 && errno != EINTR) return 1;  // launchd starts it again
    }
  }
}
