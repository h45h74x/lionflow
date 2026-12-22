import SwiftUI
import UserNotifications

/// The watch can start the app in the background to ask about the car: everything is made ready at launch. So can a
/// tap on a notification's button (see ChargeStop): the notification centre's delegate is set here, before iOS hands
/// the tap over.
final class AppDelegate: NSObject, UIApplicationDelegate {
    private let notifications = NotificationHandler()

    func application(_ application: UIApplication, didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        _ = AppHolder.shared
        UNUserNotificationCenter.current().delegate = notifications
        ChargeStop.register()
        return true
    }
}

@main
struct LionFlowApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @StateObject private var holder = AppHolder.shared

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(holder.model)
                .environmentObject(holder.platform)
                .environmentObject(holder.updates)
        }
    }
}
