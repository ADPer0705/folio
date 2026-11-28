//! Offline GPS-to-city lookup using quantized `(lat_e5, lon_e5)` coordinates.

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CityEntry {
    pub name: &'static str,
    pub lat_e5: i32,
    pub lon_e5: i32,
}

pub const BUILTIN_CITIES: &[CityEntry] = &[
    CityEntry { name: "Bengaluru", lat_e5: 1297160, lon_e5: 7759460 },
    CityEntry { name: "Mumbai", lat_e5: 1907600, lon_e5: 7287770 },
    CityEntry { name: "New Delhi", lat_e5: 2861390, lon_e5: 7720900 },
    CityEntry { name: "Goa", lat_e5: 1529930, lon_e5: 7412400 },
    CityEntry { name: "Hyderabad", lat_e5: 1738500, lon_e5: 7848670 },
    CityEntry { name: "Chennai", lat_e5: 1308270, lon_e5: 8027070 },
    CityEntry { name: "Tokyo", lat_e5: 3567620, lon_e5: 13965030 },
    CityEntry { name: "London", lat_e5: 5150720, lon_e5: -12760 },
    CityEntry { name: "New York", lat_e5: 4071280, lon_e5: -7400600 },
    CityEntry { name: "San Francisco", lat_e5: 3777490, lon_e5: -12241940 },
    CityEntry { name: "Singapore", lat_e5: 135210, lon_e5: 10381980 },
    CityEntry { name: "Berlin", lat_e5: 5252000, lon_e5: 1340500 },
];

/// Returns nearest city if within roughly ~60 km (`~0.55 deg` Euclidean box), else `None`.
pub fn nearest_city(lat_e5: i32, lon_e5: i32, cities: &[CityEntry]) -> Option<&'static str> {
    let max_dist_sq: i64 = 55_000i64 * 55_000i64;
    let mut best: Option<(&'static str, i64)> = None;
    for c in cities {
        let dlat = (lat_e5 - c.lat_e5) as i64;
        let dlon = (lon_e5 - c.lon_e5) as i64;
        let dist_sq = dlat * dlat + dlon * dlon;
        if dist_sq <= max_dist_sq && best.map_or(true, |b| dist_sq < b.1) {
            best = Some((c.name, dist_sq));
        }
    }
    best.map(|x| x.0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn matches_goa_and_rejects_ocean_coordinates() {
        assert_eq!(nearest_city(1532000, 7410000, BUILTIN_CITIES), Some("Goa"));
        assert_eq!(nearest_city(0, 0, BUILTIN_CITIES), None);
    }
}
