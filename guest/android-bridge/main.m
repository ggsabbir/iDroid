// SPDX-License-Identifier: GPL-3.0-or-later
// Lightweight iOS stub app that launches a corresponding Android app via iDroid's host FIFO.
#import <UIKit/UIKit.h>
#include <fcntl.h>
#include <string.h>
#include <unistd.h>

static const char *kLaunchFifo = "/private/var/mobile/Media/iDroidInbox/.android-launch";

static void triggerAndroidLaunch(void) {
  NSDictionary *info = NSBundle.mainBundle.infoDictionary;
  NSString *pkg = info[@"AndroidPackageName"];
  if (![pkg isKindOfClass:NSString.class] || pkg.length == 0) return;

  NSString *line = [pkg stringByAppendingString:@"\n"];
  const char *utf8 = line.UTF8String;
  if (!utf8) return;

  dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
    int fd = open(kLaunchFifo, O_WRONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd >= 0) {
      ssize_t ignored = write(fd, utf8, strlen(utf8));
      (void)ignored;
      close(fd);
    }
  });
}

@interface AndroidBridgeDelegate : UIResponder <UIApplicationDelegate>
@property(nonatomic, strong) UIWindow *window;
@end

@implementation AndroidBridgeDelegate
- (BOOL)application:(UIApplication *)application didFinishLaunchingWithOptions:(NSDictionary *)options {
  self.window = [[UIWindow alloc] initWithFrame:UIScreen.mainScreen.bounds];
  UIViewController *vc = [UIViewController new];
  vc.view.backgroundColor = UIColor.systemBackgroundColor;

  NSString *name = NSBundle.mainBundle.infoDictionary[@"CFBundleDisplayName"] ?: @"Android App";
  UILabel *label = [[UILabel alloc] initWithFrame:vc.view.bounds];
  label.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
  label.textAlignment = NSTextAlignmentCenter;
  label.font = [UIFont systemFontOfSize:22 weight:UIFontWeightSemibold];
  label.text = [NSString stringWithFormat:@"Opening %@…", name];
  [vc.view addSubview:label];

  self.window.rootViewController = vc;
  [self.window makeKeyAndVisible];
  return YES;
}

- (void)applicationDidBecomeActive:(UIApplication *)application {
  triggerAndroidLaunch();
}
@end

int main(int argc, char **argv) {
  @autoreleasepool {
    return UIApplicationMain(argc, argv, nil, NSStringFromClass(AndroidBridgeDelegate.class));
  }
}
