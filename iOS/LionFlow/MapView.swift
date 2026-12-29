import SwiftUI
import MapKit

// The Map tab: the car, the phone and the chargers nearby, on Apple's map.

/** Where the map should go next. Each one has its own number, so the same place can be asked for twice. */
private struct MapFocus: Equatable {
    let serial: Int
    let lat: Double
    let lon: Double
    let span: Double
}

private final class ChargerPin: NSObject, MKAnnotation {
    let charger: Charger
    init(_ charger: Charger) { self.charger = charger }
    var coordinate: CLLocationCoordinate2D { CLLocationCoordinate2D(latitude: charger.lat, longitude: charger.lon) }
    var title: String? { charger.name }
}

private final class CarPin: NSObject, MKAnnotation {
    @objc dynamic var coordinate: CLLocationCoordinate2D
    let title: String?
    /** The way the car points, in degrees (0 = north), when it says. */
    var heading: Double?
    init(_ coordinate: CLLocationCoordinate2D, _ title: String, _ heading: Double?) {
        self.coordinate = coordinate
        self.title = title
        self.heading = heading
    }
}

/**
 * The car seen from above: a rounded rectangle with a small arrow at the front, turned the way the car points
 * (without the arrow when the car doesn't say).
 */
private final class CarTopView: MKAnnotationView {
    static let accent = UIColor(red: 0.78, green: 0.95, blue: 0.42, alpha: 1)
    static let ink = UIColor(red: 0.05, green: 0.055, blue: 0.063, alpha: 1)

    static func picture(arrow: Bool) -> UIImage {
        UIGraphicsImageRenderer(size: CGSize(width: 30, height: 44)).image { _ in
            let body = CGRect(x: 6, y: 13, width: 18, height: 28)
            UIColor.white.setFill()
            UIBezierPath(roundedRect: body.insetBy(dx: -2.5, dy: -2.5), cornerRadius: 7).fill()
            ink.setFill()
            UIBezierPath(roundedRect: body, cornerRadius: 5).fill()
            accent.setFill()
            UIBezierPath(roundedRect: body.insetBy(dx: 2.5, dy: 2.5), cornerRadius: 3.5).fill()
            // The windscreen, so the front is clear even without the arrow.
            ink.setFill()
            UIBezierPath(roundedRect: CGRect(x: body.minX + 5, y: body.minY + 6, width: body.width - 10, height: 5), cornerRadius: 2).fill()
            if arrow {
                let tip = UIBezierPath()
                tip.move(to: CGPoint(x: 15, y: 1)); tip.addLine(to: CGPoint(x: 22, y: 10)); tip.addLine(to: CGPoint(x: 8, y: 10)); tip.close()
                tip.lineWidth = 2.5; tip.lineJoinStyle = .round
                UIColor.white.setStroke(); tip.stroke()
                accent.setFill(); tip.fill()
            }
        }
    }
    static let withArrow = picture(arrow: true)
    static let plain = picture(arrow: false)

    /** Turns the picture: the car's heading, less the way the map itself is turned. */
    func point(_ heading: Double?, mapHeading: Double) {
        image = heading == nil ? Self.plain : Self.withArrow
        let degrees = (heading ?? mapHeading) - mapHeading
        transform = CGAffineTransform(rotationAngle: CGFloat(degrees * .pi / 180))
    }
}

/** The height of the card at the bottom of the map. */
private struct CardHeight: PreferenceKey {
    static var defaultValue: CGFloat = 0
    static func reduce(value: inout CGFloat, nextValue: () -> CGFloat) { value = max(value, nextValue()) }
}

/** One thing the planner puts on the map: the start, a place on the way, the destination, a charging stop or a charger near the route. */
private struct PlanPinData: Equatable {
    enum Kind { case start, via, end, stop, charger }
    let kind: Kind
    let lat: Double
    let lon: Double
    var number = 0
    var chargerId: String? = nil
    var title = ""
    var key: String { "\(kind)|\(number)|\(chargerId ?? "")|\(lat),\(lon)" }
}

private final class PlanPin: NSObject, MKAnnotation {
    let data: PlanPinData
    /** Settable: a stop on the way can be dragged on the map. */
    @objc dynamic var coordinate: CLLocationCoordinate2D
    var title: String? { data.title }
    init(_ d: PlanPinData) {
        data = d
        coordinate = CLLocationCoordinate2D(latitude: d.lat, longitude: d.lon)
    }
}

/** The place a finger was held on. */
private final class HeldPin: NSObject, MKAnnotation {
    let coordinate: CLLocationCoordinate2D
    init(_ coordinate: CLLocationCoordinate2D) { self.coordinate = coordinate }
}

private struct CarMap: UIViewRepresentable {
    let car: CLLocationCoordinate2D?
    let carHeading: Double?
    let carName: String
    let chargers: [Charger]
    let showsUser: Bool
    let dark: Bool
    let focus: MapFocus?
    /** How much of the bottom of the map the card on top of it covers. */
    let covered: CGFloat
    /** The planned route (drawn as a line), what the plan puts on the map, and the room to leave around the route when it is shown whole. */
    var route: RouteData? = nil
    var pins: [PlanPinData] = []
    var fit = UIEdgeInsets(top: 110, left: 40, bottom: 40, right: 40)
    var onSelectPlan: (String?) -> Void = { _ in }
    /** A stop on the way (its number in the plan's stops on the way) was dragged to this position. */
    var onDragVia: (Int, Double, Double) -> Void = { _, _, _ in }
    /** The map stopped moving, zoomed in enough: the part on show (south, west, north, east), to load its chargers. */
    var onRegion: (Double, Double, Double, Double) -> Void = { _, _, _, _ in }
    /** Satellite pictures with the roads and names on top, instead of the street map. */
    var satellite = false
    /** The place a finger was held on (it gets a pin), and what to do when a finger is held somewhere. */
    var held: CLLocationCoordinate2D? = nil
    var onHold: (Double, Double) -> Void = { _, _ in }
    let onSelect: (Charger?) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func makeUIView(context: Context) -> MKMapView {
        let map = MKMapView()
        map.delegate = context.coordinator
        map.showsCompass = true
        map.showsScale = true
        map.pointOfInterestFilter = .excludingAll
        map.register(MKMarkerAnnotationView.self, forAnnotationViewWithReuseIdentifier: "charger")
        map.register(MKMarkerAnnotationView.self, forAnnotationViewWithReuseIdentifier: "plan")
        map.register(CarTopView.self, forAnnotationViewWithReuseIdentifier: "car")
        map.register(MKMarkerAnnotationView.self, forAnnotationViewWithReuseIdentifier: "held")
        let hold = UILongPressGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.hold(_:)))
        hold.delegate = context.coordinator
        map.addGestureRecognizer(hold)
        return map
    }

    func updateUIView(_ map: MKMapView, context: Context) {
        let coordinator = context.coordinator
        coordinator.parent = self
        map.overrideUserInterfaceStyle = dark ? .dark : .light
        let type: MKMapType = satellite ? .hybridFlyover : .standard
        if map.mapType != type { map.mapType = type }
        map.showsUserLocation = showsUser
        // Apple's logo and legal link, the compass and the scale stay clear of the app's own buttons and card.
        let margins = UIEdgeInsets(top: 68, left: 4, bottom: covered, right: 4)
        if map.layoutMargins != margins { map.layoutMargins = margins }

        // The car.
        let carPin = map.annotations.compactMap { $0 as? CarPin }.first
        if let car = car {
            if let pin = carPin {
                if pin.coordinate.latitude != car.latitude || pin.coordinate.longitude != car.longitude { pin.coordinate = car }
                if pin.heading != carHeading {
                    pin.heading = carHeading
                    (map.view(for: pin) as? CarTopView)?.point(carHeading, mapHeading: map.camera.heading)
                }
            } else {
                map.addAnnotation(CarPin(car, carName, carHeading))
            }
        } else if let pin = carPin {
            map.removeAnnotation(pin)
        }

        // The place a finger was held on.
        let heldPin = map.annotations.compactMap { $0 as? HeldPin }.first
        if heldPin?.coordinate.latitude != held?.latitude || heldPin?.coordinate.longitude != held?.longitude {
            if let pin = heldPin { map.removeAnnotation(pin) }
            if let at = held { map.addAnnotation(HeldPin(at)) }
        }

        // The chargers: only what changed is added or taken away, so the map doesn't flicker.
        let wanted = Dictionary(chargers.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        let shown = map.annotations.compactMap { $0 as? ChargerPin }
        let gone = shown.filter { wanted[$0.charger.id] == nil }
        if !gone.isEmpty { map.removeAnnotations(gone) }
        let have = Set(shown.map { $0.charger.id })
        let fresh = chargers.filter { !have.contains($0.id) }
        if !fresh.isEmpty { map.addAnnotations(fresh.map { ChargerPin($0) }) }

        // What the trip planner shows: the same way, only what changed.
        let wantedPins = Dictionary(pins.map { ($0.key, $0) }, uniquingKeysWith: { first, _ in first })
        let shownPins = map.annotations.compactMap { $0 as? PlanPin }
        let gonePins = shownPins.filter { wantedPins[$0.data.key] == nil }
        if !gonePins.isEmpty { map.removeAnnotations(gonePins) }
        let havePins = Set(shownPins.map { $0.data.key })
        let freshPins = pins.filter { !havePins.contains($0.key) }
        if !freshPins.isEmpty { map.addAnnotations(freshPins.map { PlanPin($0) }) }

        // The planned route: drawn once per route, and shown whole when a new one arrives.
        let routeId = route.map { ObjectIdentifier($0) }
        if routeId != coordinator.routeId {
            coordinator.routeId = routeId
            map.removeOverlays(map.overlays)
            if let r = route, r.size > 1 {
                var coords: [CLLocationCoordinate2D] = []
                var last = -1.0
                for i in 0..<r.size {
                    // Points closer than ~30 m are skipped to keep it light.
                    if i != r.size - 1 && last >= 0 && r.km[i] - last < 0.03 { continue }
                    coords.append(CLLocationCoordinate2D(latitude: r.lat[i], longitude: r.lon[i]))
                    last = r.km[i]
                }
                let line = MKPolyline(coordinates: coords, count: coords.count)
                map.addOverlay(line, level: .aboveRoads)
                map.setVisibleMapRect(line.boundingMapRect, edgePadding: fit, animated: true)
            }
        }

        if let f = focus, f.serial != coordinator.lastFocus {
            let first = coordinator.lastFocus == nil
            coordinator.lastFocus = f.serial
            let region = MKCoordinateRegion(center: CLLocationCoordinate2D(latitude: f.lat, longitude: f.lon),
                                            span: MKCoordinateSpan(latitudeDelta: f.span, longitudeDelta: f.span))
            map.setRegion(region, animated: !first)
        }
    }

    final class Coordinator: NSObject, MKMapViewDelegate, UIGestureRecognizerDelegate {
        var parent: CarMap
        var lastFocus: Int?
        var routeId: ObjectIdentifier?
        init(_ parent: CarMap) { self.parent = parent }

        private static let lime = UIColor(red: 0.78, green: 0.95, blue: 0.42, alpha: 1)
        private static let amber = UIColor(red: 1.0, green: 0.71, blue: 0.28, alpha: 1)
        private static let ink = UIColor(red: 0.05, green: 0.055, blue: 0.063, alpha: 1)

        /** Hold a finger anywhere: a pin lands there, and the card tells what it is and takes you there. */
        @objc func hold(_ g: UILongPressGestureRecognizer) {
            guard g.state == .began, let map = g.view as? MKMapView else { return }
            let point = g.location(in: map)
            let at = map.convert(point, toCoordinateFrom: map)
            UIImpactFeedbackGenerator(style: .medium).impactOccurred()
            map.selectedAnnotations.forEach { map.deselectAnnotation($0, animated: false) }
            parent.onHold(at.latitude, at.longitude)
            // The cards cover the bottom of the map: a pin down there is brought up into view.
            if point.y > map.bounds.height * (parent.route == nil ? 0.62 : 0.38) { map.setCenter(at, animated: true) }
        }

        /** A finger on a pin belongs to the pin: a stop on the way is dragged like that. */
        func gestureRecognizer(_ g: UIGestureRecognizer, shouldReceive touch: UITouch) -> Bool {
            var v = touch.view
            while let view = v {
                if view is MKAnnotationView { return false }
                v = view.superview
            }
            return true
        }

        func mapView(_ mapView: MKMapView, viewFor annotation: MKAnnotation) -> MKAnnotationView? {
            if annotation is HeldPin {
                let view = mapView.dequeueReusableAnnotationView(withIdentifier: "held", for: annotation) as? MKMarkerAnnotationView
                view?.markerTintColor = UIColor(red: 0.90, green: 0.28, blue: 0.30, alpha: 1)
                view?.displayPriority = .required
                view?.clusteringIdentifier = nil
                view?.zPriority = .max
                view?.animatesWhenAdded = true
                return view
            }
            if let pin = annotation as? ChargerPin {
                let view = mapView.dequeueReusableAnnotationView(withIdentifier: "charger", for: annotation) as? MKMarkerAnnotationView
                let fast = pin.charger.maxKw >= 50
                view?.markerTintColor = fast ? Coordinator.amber : Coordinator.lime
                view?.glyphImage = UIImage(systemName: "bolt.fill")
                view?.glyphTintColor = Coordinator.ink
                view?.clusteringIdentifier = "charger"
                view?.displayPriority = .defaultHigh
                view?.titleVisibility = .hidden
                return view
            }
            if let pin = annotation as? PlanPin {
                let view = mapView.dequeueReusableAnnotationView(withIdentifier: "plan", for: annotation) as? MKMarkerAnnotationView
                view?.glyphText = nil
                view?.glyphImage = nil
                view?.clusteringIdentifier = nil
                view?.titleVisibility = .hidden
                view?.glyphTintColor = Coordinator.ink
                view?.displayPriority = .required
                view?.zPriority = .defaultUnselected
                view?.isDraggable = pin.data.kind == .via
                switch pin.data.kind {
                case .start:
                    view?.markerTintColor = Coordinator.amber
                    view?.glyphImage = UIImage(systemName: "car.fill")
                case .via:
                    view?.markerTintColor = UIColor.systemGray
                    view?.glyphImage = UIImage(systemName: "mappin")
                    view?.glyphTintColor = UIColor.white
                case .end:
                    view?.markerTintColor = Coordinator.ink
                    view?.glyphImage = UIImage(systemName: "flag.fill")
                    view?.glyphTintColor = UIColor.white
                case .stop:
                    view?.markerTintColor = Coordinator.lime
                    view?.glyphText = "\(pin.data.number)"
                    view?.zPriority = .max
                case .charger:
                    view?.markerTintColor = UIColor.systemGray2
                    view?.glyphImage = UIImage(systemName: "bolt.fill")
                    view?.glyphTintColor = UIColor.white
                    view?.clusteringIdentifier = "planCharger"
                    view?.displayPriority = .defaultLow
                }
                return view
            }
            if let pin = annotation as? CarPin {
                let view = mapView.dequeueReusableAnnotationView(withIdentifier: "car", for: annotation) as? CarTopView
                view?.point(pin.heading, mapHeading: mapView.camera.heading)
                view?.displayPriority = .required
                view?.clusteringIdentifier = nil
                view?.zPriority = .max
                return view
            }
            return nil
        }

        func mapView(_ mapView: MKMapView, rendererFor overlay: MKOverlay) -> MKOverlayRenderer {
            guard let line = overlay as? MKPolyline else { return MKOverlayRenderer(overlay: overlay) }
            let r = MKPolylineRenderer(polyline: line)
            r.strokeColor = UIColor(red: 0.20, green: 0.47, blue: 0.96, alpha: 0.95)
            r.lineWidth = 5
            r.lineJoin = .round
            r.lineCap = .round
            return r
        }

        /** The map was turned: turn the car with it, so it keeps pointing the right way. */
        func mapView(_ mapView: MKMapView, regionDidChangeAnimated animated: Bool) {
            for case let pin as CarPin in mapView.annotations {
                (mapView.view(for: pin) as? CarTopView)?.point(pin.heading, mapHeading: mapView.camera.heading)
            }
            // Chargers follow the map: wherever it is moved to (zoomed in about as far as zoom 10 on Android), its chargers are loaded.
            let r = mapView.region
            let width = Double(mapView.bounds.width)
            if parent.route == nil, width > 0, r.span.longitudeDelta > 0, r.span.longitudeDelta <= 360 * width / (512 * 1024) {
                parent.onRegion(r.center.latitude - r.span.latitudeDelta / 2, r.center.longitude - r.span.longitudeDelta / 2,
                                r.center.latitude + r.span.latitudeDelta / 2, r.center.longitude + r.span.longitudeDelta / 2)
            }
        }

        func mapView(_ mapView: MKMapView, annotationView view: MKAnnotationView, didChange newState: MKAnnotationView.DragState, fromOldState oldState: MKAnnotationView.DragState) {
            guard let pin = view.annotation as? PlanPin, pin.data.kind == .via else { return }
            if newState == .ending || newState == .canceling {
                view.dragState = .none
                if newState == .ending { parent.onDragVia(pin.data.number, pin.coordinate.latitude, pin.coordinate.longitude) }
            }
        }

        func mapView(_ mapView: MKMapView, didSelect view: MKAnnotationView) {
            if let pin = view.annotation as? ChargerPin {
                parent.onSelect(pin.charger)
            } else if let pin = view.annotation as? PlanPin {
                if let id = pin.data.chargerId { parent.onSelectPlan(id) }
            } else if let cluster = view.annotation as? MKClusterAnnotation {
                // A bunch of chargers: go closer, so they come apart.
                mapView.showAnnotations(cluster.memberAnnotations, animated: true)
            }
        }

        func mapView(_ mapView: MKMapView, didDeselect view: MKAnnotationView) {
            if view.annotation is ChargerPin { parent.onSelect(nil) }
        }
    }
}

/** A box with only its top corners rounded: the sheet that comes up from the bottom. */
private struct TopRounded: Shape {
    var radius: CGFloat = 24
    func path(in rect: CGRect) -> Path {
        Path(UIBezierPath(roundedRect: rect, byRoundingCorners: [.topLeft, .topRight], cornerRadii: CGSize(width: radius, height: radius)).cgPath)
    }
}

struct MapView: View {
    @EnvironmentObject private var model: AppModel
    var body: some View { MapScreen(p: model.planner) }
}

private struct MapScreen: View {
    @ObservedObject var p: Planner
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var platform: Platform
    @Environment(\.lf) private var c
    @State private var selected: Charger?
    /** The place a finger was held on (its name is empty while the address is found). */
    @State private var held: Place?
    @State private var filter = "all"
    @State private var focus: MapFocus?
    @State private var serial = 0
    @State private var cardHeight: CGFloat = 96
    /** A charger along the planned route that was tapped on the map. */
    @State private var selPlan: String?
    /** The list of saved trips, opened from its chip on the map. */
    @State private var showSaved = false
    /** Satellite pictures on the map (remembered). */
    @AppStorage("mapSatellite") private var satellite = false
    /** The plan's sheet on a phone: tall, or small so the map shows. */
    @State private var tall = true

    private func go(_ lat: Double, _ lon: Double, _ span: Double) {
        serial += 1
        focus = MapFocus(serial: serial, lat: lat, lon: lon, span: span)
    }

    private func showMe() {
        model.loadLocationAndWeather()
        if let me = platform.lastKnownLocation() {
            go(me.lat, me.lon, 0.03)
        } else if platform.locationDenied {
            platform.openAppSettings()
        } else if !platform.locationAllowed {
            platform.requestLocation()
        } else if let st = model.ui.status, let lat = st.lat, let lon = st.lon {
            go(lat, lon, 0.03)
        }
    }

    private func start() {
        let ui = model.ui
        if focus == nil {
            if let st = ui.status, let lat = st.lat, let lon = st.lon {
                go(lat, lon, 0.045)
            } else if let lat = ui.myLat, let lon = ui.myLon {
                go(lat, lon, 0.045)
            }
        }
        if !platform.locationAllowed && !platform.locationDenied { platform.requestLocation() }
        if ui.chargers.isEmpty { model.loadChargers() }
    }

    private func openPlanner() {
        p.open = true
        p.editing = true
        selected = nil
        held = nil
        showSaved = false
        if model.ui.trips.isEmpty && !model.ui.tripsLoading { model.loadTrips() }
    }

    /** A finger was held on the map: the place shows at once, and its address when it is found. */
    private func hold(_ lat: Double, _ lon: Double) {
        held = Place(name: "", detail: "", lat: lat, lon: lon)
        selected = nil
        selPlan = nil
        showSaved = false
        Task {
            let place = await p.placeAt(lat, lon)
            if let now = held, now.lat == lat, now.lon == lon { held = place }
        }
    }

    /** With its coordinates as the name when the address isn't found yet. */
    private func named(_ place: Place) -> Place {
        var out = place
        if out.name.isEmpty { out.name = Planner.coordinates(place.lat, place.lon) }
        return out
    }

    private func planTrip(to place: Place) {
        held = nil
        tall = true
        if model.ui.trips.isEmpty && !model.ui.tripsLoading { model.loadTrips() }
        p.driveTo(named(place))
    }

    private func openSaved(_ t: SavedTrip) {
        showSaved = false
        selected = nil
        held = nil
        tall = true
        p.open = true
        p.editing = false
        p.openTrip(t)
    }

    /** What the plan puts on the map: start, places on the way, destination, the numbered stops and the other chargers near the route. */
    private func planPins() -> [PlanPinData] {
        var out: [PlanPinData] = []
        if let f = p.planFrom { out.append(PlanPinData(kind: .start, lat: f.lat, lon: f.lon, title: placeName(f))) }
        for (i, v) in p.planVias.enumerated() {
            let dest = p.planRound && i == p.planVias.count - 1
            out.append(PlanPinData(kind: dest ? .end : .via, lat: v.lat, lon: v.lon, number: i, title: placeName(v)))
        }
        if !p.planRound, let t = p.planTo { out.append(PlanPinData(kind: .end, lat: t.lat, lon: t.lon, title: placeName(t))) }
        let stops = p.plan?.stops ?? []
        var stopIds = Set<String>()
        for (i, s) in stops.enumerated() {
            stopIds.insert(s.charger.id)
            out.append(PlanPinData(kind: .stop, lat: s.charger.lat, lon: s.charger.lon, number: i + 1, chargerId: s.charger.id, title: s.charger.name))
        }
        // The other fast chargers near the route: tap one to charge there instead. A long route has hundreds; show an even pick.
        let others = p.chargers.filter { !stopIds.contains($0.id) }
        let step = max(1, others.count / 150)
        for (i, ch) in others.enumerated() where i % step == 0 {
            out.append(PlanPinData(kind: .charger, lat: ch.lat, lon: ch.lon, chargerId: ch.id, title: ch.name))
        }
        return out
    }

    var body: some View {
        GeometryReader { geo in screen(geo.size) }
            .onAppear(perform: start)
            .onChange(of: model.ui.status?.lat) { _ in if focus == nil { start() } }
            .onChange(of: p.open) { open in if !open { selPlan = nil } }
            // While the map is on show: the car's position as often as it is worth asking while the car drives (every
            // 5 seconds), and the whole status every 30 seconds, which also tells when it starts or stops driving.
            .task {
                var n = 0
                while !Task.isCancelled {
                    if UIApplication.shared.applicationState == .active {
                        if n % 6 == 0 { model.refresh() } else if model.ui.status?.moving == true { await model.refreshPosition() }
                        n += 1
                    }
                    try? await Task.sleep(nanoseconds: 5_000_000_000)
                }
            }
    }

    private func screen(_ size: CGSize) -> some View {
        let ui = model.ui
        let st = ui.status
        // Big screens (iPad, landscape): the planner sits beside the map. Phones: a full-screen form, then a sheet over the map.
        let wide = size.width >= 700
        let showForm = p.open && !wide && (p.editing || p.plan == nil)
        let showSheet = p.open && !wide && !showForm
        let planning = p.open && p.route != nil
        let sheetH: CGFloat = tall ? size.height * 0.58 : 172
        let chargers = planning ? [] : (filter == "fast" ? ui.chargers.filter { $0.maxKw >= 50 } : ui.chargers)
        var car: CLLocationCoordinate2D? = nil
        if let lat = st?.lat, let lon = st?.lon { car = CLLocationCoordinate2D(latitude: lat, longitude: lon) }
        let fit = UIEdgeInsets(top: 110, left: wide ? 430 : 40, bottom: wide ? 48 : size.height * 0.6, right: 60)
        return ZStack(alignment: .topLeading) {
            CarMap(car: car, carHeading: st?.heading, carName: model.prefs.carName, chargers: chargers, showsUser: platform.locationAllowed, dark: c.isDark, focus: focus,
                   covered: p.open ? (showSheet ? sheetH : 0) : cardHeight + 20,
                   route: planning ? p.route : nil, pins: planning ? planPins() : [], fit: fit, onSelectPlan: { selPlan = $0; selected = nil }, onDragVia: { p.dragStop($0, $1, $2) },
                   onRegion: { model.loadChargersInView($0, $1, $2, $3) }, satellite: satellite,
                   held: held.map { CLLocationCoordinate2D(latitude: $0.lat, longitude: $0.lon) }, onHold: hold) { sel in
                selected = sel
                if sel != nil { held = nil }
            }
                .ignoresSafeArea(edges: .top)
            if !p.open {
                browse(st)
            } else if wide {
                sidePanel
            } else if showForm {
                formScreen
            } else {
                planOverMap(sheetH)
            }
            if p.open && !showForm {
                planCharger(wide)
                heldOnTrip(wide)
            }
        }
    }

    // ---------------- not planning: search, filters, saved trips, the car ----------------

    private func browse(_ st: VehicleStatus?) -> some View {
        let electric = st?.energyType == "Electric"
        return VStack(alignment: .leading, spacing: 8) {
            HStack(alignment: .top, spacing: 8) {
                VStack(alignment: .leading, spacing: 8) {
                    // The trip planner is for fully electric cars.
                    if electric { searchPill }
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            FilterChip(text: "All", active: filter == "all") { filter = "all" }
                            FilterChip(text: "Fast 50 kW+", active: filter == "fast") { filter = "fast" }
                            if electric && !p.savedTrips.isEmpty { savedChip }
                        }
                        .padding(.vertical, 4)
                        .padding(.horizontal, 2)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                // Satellite pictures or the street map.
                Button(action: { satellite.toggle() }) {
                    LfIcon(satellite ? "map.fill" : "globe.europe.africa.fill", c.text, 20).frame(width: 48, height: 48)
                        .background(RoundedRectangle(cornerRadius: 16, style: .continuous).fill(c.card))
                        .softShadow(c, 6)
                        .contentShape(Rectangle())
                }
                .buttonStyle(LfPress())
                .accessibilityLabel(Text(verbatim: tr(satellite ? "Map" : "Satellite")))
                Button(action: showMe) {
                    LfIcon("location.fill", Color(hex: 0xFF3D7BE0), 20).frame(width: 48, height: 48)
                        .background(RoundedRectangle(cornerRadius: 16, style: .continuous).fill(c.card))
                        .softShadow(c, 6)
                        .contentShape(Rectangle())
                }
                .buttonStyle(LfPress())
                .accessibilityLabel(Text(verbatim: tr("Show my location")))
            }
            // The saved trips, right on the map: tap one and its route and stops are shown.
            if showSaved && electric {
                ScrollView {
                    SavedTripsList(p: p, title: false, onOpen: openSaved).padding(8)
                }
                .frame(maxWidth: 420, maxHeight: min(CGFloat(p.savedTrips.count) * 52 + 24, 320))
                .background(RoundedRectangle(cornerRadius: 20, style: .continuous).fill(c.card))
                .overlay(RoundedRectangle(cornerRadius: 20, style: .continuous).strokeBorder(c.line, lineWidth: 1))
                .softShadow(c, 8)
            }
            if let error = model.ui.chargerError {
                T(error).font(LfType.small).foregroundColor(c.text).lineLimit(2)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                    .background(RoundedRectangle(cornerRadius: 12, style: .continuous).fill(c.card))
                    .tap { model.loadChargers() }
            }
            Spacer(minLength: 0)
            bottomCard(st)
                .background(GeometryReader { g in Color.clear.preference(key: CardHeight.self, value: g.size.height) })
        }
        .padding(12)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .onPreferenceChange(CardHeight.self) { h in
            if abs(h - cardHeight) > 1 { cardHeight = h }
        }
    }

    private var searchPill: some View {
        HStack(spacing: 10) {
            LfIcon("magnifyingglass", c.muted, 18)
            T("Plan a trip: where to?").font(LfType.body).foregroundColor(c.muted).lineLimit(1).frame(maxWidth: .infinity, alignment: .leading)
            LfIcon(LfIcons.route, c.accentInk, 18)
        }
        .padding(.horizontal, 16)
        .frame(maxWidth: 420, minHeight: 48)
        .background(Capsule().fill(c.card))
        .overlay(Capsule().strokeBorder(c.line, lineWidth: 1))
        .softShadow(c, 6)
        .tap(openPlanner)
    }

    private var savedChip: some View {
        HStack(spacing: 6) {
            LfIcon(LfIcons.route, showSaved ? c.onAccent : c.accentInk, 15)
            Plain(tr("Saved trips") + " · \(p.savedTrips.count)").font(.system(size: 13, weight: .semibold)).foregroundColor(showSaved ? c.onAccent : c.text).lineLimit(1)
        }
        .padding(.horizontal, 14)
        .frame(minHeight: 40)
        .background(Capsule().fill(showSaved ? c.accent : c.card))
        .overlay(Capsule().strokeBorder(showSaved ? c.accent : c.line, lineWidth: 1))
        .softShadow(c, 4)
        .tap { showSaved.toggle(); selected = nil; held = nil }
    }

    // ---------------- planning ----------------

    private func planHeader(back: Bool, _ onClose: @escaping () -> Void) -> some View {
        HStack(spacing: 4) {
            if back {
                Button(action: onClose) { LfIcon("chevron.left", c.text, 20).frame(width: 44, height: 44).contentShape(Rectangle()) }
                    .buttonStyle(LfPress())
                    .accessibilityLabel(Text(verbatim: tr("Back")))
            }
            T("Plan a trip").font(LfType.stat).foregroundColor(c.text).frame(maxWidth: .infinity, alignment: .leading)
            if !back {
                Button(action: onClose) { LfIcon(LfIcons.close, c.muted, 20).frame(width: 44, height: 44).contentShape(Rectangle()) }
                    .buttonStyle(LfPress())
                    .accessibilityLabel(Text(verbatim: tr("Close")))
            }
        }
        .padding(.leading, back ? 4 : 16)
        .padding(.trailing, 6)
        .padding(.vertical, 6)
    }

    /** Big screens: a panel beside the map with the form on top and the plan under it. */
    private var sidePanel: some View {
        VStack(spacing: 0) {
            planHeader(back: false) { p.close() }
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    PlanForm(p: p)
                    if p.plan != nil {
                        Rectangle().fill(c.line).frame(height: 1)
                        PlanResult(p: p, options: false) { la, lo in go(la, lo, 0.02) }
                    }
                }
                .padding(.horizontal, 16)
                .padding(.bottom, 16)
            }
        }
        .frame(width: 392)
        .frame(maxHeight: .infinity)
        .background(RoundedRectangle(cornerRadius: 24, style: .continuous).fill(c.card))
        .overlay(RoundedRectangle(cornerRadius: 24, style: .continuous).strokeBorder(c.line, lineWidth: 1))
        .softShadow(c)
        .padding(12)
    }

    /** Phones: the address form fills the screen, so the keyboard has room. */
    private var formScreen: some View {
        VStack(spacing: 0) {
            planHeader(back: true) { if p.plan != nil { p.editing = false } else { p.close() } }
            ScrollView {
                // On a screen between phone and tablet size the form keeps a readable width, in the middle.
                PlanForm(p: p).padding(.horizontal, 16).padding(.bottom, 16).frame(maxWidth: 600).frame(maxWidth: .infinity)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(c.bg.ignoresSafeArea())
    }

    /** Phones: the trip's name on top, and the plan as a sheet over the map. Tap or drag the handle to make it small or tall. */
    private func planOverMap(_ sheetH: CGFloat) -> some View {
        let names: [String]
        if p.planRound { names = [p.planFrom.map { placeName($0) }, p.planVias.last.map { placeName($0) }].compactMap { $0 } }
        else { names = [p.planFrom.map { placeName($0) }, p.planTo.map { placeName($0) }].compactMap { $0 } }
        return VStack(spacing: 0) {
            HStack(spacing: 10) {
                HStack(spacing: 10) {
                    LfIcon(LfIcons.route, c.accentInk, 18)
                    Plain(names.joined(separator: p.planRound ? " ⇄ " : " → ")).font(LfType.label).foregroundColor(c.text).lineLimit(1).frame(maxWidth: .infinity, alignment: .leading)
                }
                .frame(minHeight: 48)
                .tap { p.editing = true }
                Button(action: { p.close() }) { LfIcon(LfIcons.close, c.muted, 18).frame(width: 40, height: 44).contentShape(Rectangle()) }
                    .buttonStyle(LfPress())
                    .accessibilityLabel(Text(verbatim: tr("Close the trip")))
            }
            .padding(.leading, 14)
            .padding(.trailing, 4)
            .background(RoundedRectangle(cornerRadius: 18, style: .continuous).fill(c.card))
            .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).strokeBorder(c.line, lineWidth: 1))
            .softShadow(c, 6)
            .padding(12)
            Spacer(minLength: 0)
            VStack(spacing: 0) {
                Capsule().fill(c.bar).frame(width: 40, height: 4)
                    .frame(maxWidth: .infinity, minHeight: 28)
                    .contentShape(Rectangle())
                    .onTapGesture { withAnimation(.easeOut(duration: 0.2)) { tall.toggle() } }
                    .gesture(DragGesture(minimumDistance: 8).onEnded { g in
                        withAnimation(.easeOut(duration: 0.2)) { if g.translation.height < -16 { tall = true } else if g.translation.height > 16 { tall = false } }
                    })
                    .accessibilityLabel(Text(verbatim: tr(tall ? "Less" : "More")))
                ScrollView {
                    PlanResult(p: p, options: true) { la, lo in
                        withAnimation(.easeOut(duration: 0.2)) { tall = false }
                        go(la, lo, 0.02)
                    }
                    .padding(.horizontal, 16)
                    .padding(.bottom, 16)
                    .frame(maxWidth: 600)
                    .frame(maxWidth: .infinity)
                }
            }
            .frame(maxWidth: .infinity)
            .frame(height: sheetH)
            .background(TopRounded().fill(c.card))
            .softShadow(c, 16)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    /** A charger along the route that was tapped on the map: charge there, or take the stop out. */
    @ViewBuilder private func planCharger(_ wide: Bool) -> some View {
        if let id = selPlan, let ch = p.chargers.first(where: { $0.id == id }) {
            let isStop = p.plan?.stops.contains { $0.charger.id == id } == true
            let card = PlanChargerCard(ch: ch, isStop: isStop, onAdd: { p.addStop(id); selPlan = nil }, onRemove: { p.removeStop(id); selPlan = nil }, onClose: { selPlan = nil })
                .frame(maxWidth: 420)
            if wide {
                VStack { Spacer(minLength: 0); card }
                    .padding(.leading, 416).padding(.trailing, 12).padding(.bottom, 16)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                card.padding(.horizontal, 12).padding(.top, 76)
            }
        }
    }

    /** A place held on the map while a trip is on show: make it a stop on the way. */
    @ViewBuilder private func heldOnTrip(_ wide: Bool) -> some View {
        if let h = held {
            let add: (() -> Void)? = p.route != nil && p.canAddStop ? { held = nil; p.addVia(named(h)) } : nil
            let card = PlaceCard(p: p, place: h, onPlan: nil, onAddStop: add, onClose: { held = nil })
                .padding(14)
                .background(RoundedRectangle(cornerRadius: 20, style: .continuous).fill(c.card))
                .overlay(RoundedRectangle(cornerRadius: 20, style: .continuous).strokeBorder(c.line, lineWidth: 1))
                .softShadow(c)
                .frame(maxWidth: 420)
            if wide {
                VStack { Spacer(minLength: 0); card }
                    .padding(.leading, 416).padding(.trailing, 12).padding(.bottom, 16)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                card.padding(.horizontal, 12).padding(.top, 76)
            }
        }
    }

    /** The place held on the map, the tapped charger, or the car. */
    private func bottomCard(_ st: VehicleStatus?) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            if let h = held {
                // The trip planner is for fully electric cars.
                PlaceCard(p: p, place: h, onPlan: st?.energyType == "Electric" ? { planTrip(to: h) } : nil, onAddStop: nil, onClose: { held = nil })
            } else if let sel = selected {
                chargerCard(sel)
            } else {
                HStack(spacing: 12) {
                    LfIcon(LfIcons.car, c.accentInk, 20).frame(width: 40, height: 40).background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(c.raised))
                    VStack(alignment: .leading, spacing: 0) {
                        T("Your car").font(LfType.label).foregroundColor(c.text)
                        T(st?.lat != nil ? (st?.moving == true ? "Driving" : "Parked") + " · tap a charger, or hold the map to choose a place" : "Position not available yet")
                            .font(LfType.small).foregroundColor(c.muted)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    if let lat = st?.lat, let lon = st?.lon {
                        T("Go").font(LfType.label).foregroundColor(c.accentInk).padding(8).tap { go(lat, lon, 0.012) }
                    }
                }
            }
            T(model.ui.chargers.isEmpty ? "Map: Apple Maps" : model.ui.chargers.contains { $0.id.hasPrefix("irve-") } ? "Map: Apple Maps · Chargers: IRVE (data.gouv.fr)" : "Map: Apple Maps · Chargers: OpenStreetMap").font(.system(size: 10)).foregroundColor(c.muted)
                .tap { platform.openUrl("https://www.openstreetmap.org/copyright") }
        }
        .padding(16)
        .frame(maxWidth: 520, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 24, style: .continuous).fill(c.card))
        .overlay(RoundedRectangle(cornerRadius: 24, style: .continuous).strokeBorder(c.line, lineWidth: 1))
        .softShadow(c)
        .frame(maxWidth: .infinity)
    }

    @ViewBuilder private func chargerCard(_ sel: Charger) -> some View {
        let place = "\(Fmt.fixed(sel.lat, 6)),\(Fmt.fixed(sel.lon, 6))"
        HStack(alignment: .top) {
            VStack(alignment: .leading, spacing: 3) {
                Plain(sel.name).font(.system(size: 17, weight: .semibold)).foregroundColor(c.text)
                T(details(sel)).font(LfType.small).foregroundColor(c.muted)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            Button(action: { selected = nil }) { LfIcon(LfIcons.close, c.muted, 20).frame(width: 36, height: 36).contentShape(Rectangle()) }
                .buttonStyle(LfPress())
                .accessibilityLabel(Text(verbatim: tr("Close")))
        }
        HStack(spacing: 10) {
            PrimaryButton("Navigate", icon: "location.fill") { platform.openUrl("https://maps.apple.com/?daddr=\(place)&dirflg=d") }
            // Google Maps opens in its app when it is installed, else in the browser.
            SecondaryButton("Google Maps") { platform.openUrl("https://www.google.com/maps/dir/?api=1&destination=\(place)&travelmode=driving") }
        }
    }

    private func details(_ sel: Charger) -> String {
        var bits: [String] = []
        if !sel.address.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { bits.append(sel.address) }
        if sel.maxKw > 0 { bits.append("\(JSONValue.javaInt(sel.maxKw)) kW") }
        bits.append("\(sel.points) points")
        return bits.joined(separator: " · ")
    }
}

private struct FilterChip: View {
    @Environment(\.lf) private var c
    let text: String
    let active: Bool
    let action: () -> Void
    var body: some View {
        Button(action: action) {
            T(text).font(.system(size: 13, weight: .semibold)).foregroundColor(active ? c.onAccent : c.text)
                .padding(.horizontal, 14)
                .frame(minHeight: 40)
                .background(Capsule().fill(active ? c.accent : c.card))
                .overlay(Capsule().strokeBorder(active ? c.accent : c.line, lineWidth: 1))
                .softShadow(c, 4)
                .contentShape(Capsule())
        }
        .buttonStyle(LfPress())
        .accessibilityAddTraits(active ? [.isSelected] : [])
    }
}
