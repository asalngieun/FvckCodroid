---
name: android-architecture
description: Android app architecture - ViewModel and unidirectional state, StateFlow, Repository, Room with migrations, Navigation, and Hilt/KSP wiring. Load when adding a screen, data layer, or DI.
---

# Android architecture

Use this for a new feature/screen, a ViewModel, a Room database, navigation, or dependency injection.

## Layers

- **UI**: Activities/Fragments or Composables. They render state and send events up; no business logic,
  no direct database or network calls.
- **ViewModel**: holds screen state, survives configuration changes, exposes a single `StateFlow<UiState>`
  and functions for user actions. It calls repositories, never Android `View`/`Context` types (except
  `Application` via `AndroidViewModel` when unavoidable).
- **Repository**: one per data source/domain; hides whether data comes from Room, network, or DataStore.
  Returns `Flow`/`suspend` results, maps DTOs to domain/UI models, handles caching.
- **Data**: Room entities/DAOs, Retrofit services, DataStore preferences.

## Unidirectional state (UDF)

- One immutable `data class XxxUiState(...)` per screen, exposed as `StateFlow` from the ViewModel
  (`private val _state = MutableStateFlow(XxxUiState()); val state = _state.asStateFlow()`).
- Update with `_state.update { it.copy(loading = true) }`; never mutate the state object in place.
- Collect in Compose with `collectAsStateWithLifecycle()` and pass values + lambdas down.
- Put one-shot effects (navigation, snackbar) in a `Channel` exposed as `receiveAsFlow()` and handle
  them in `LaunchedEffect`.
- Keep `viewModelScope` for work that should cancel when the ViewModel clears; use
  `repeatOnLifecycle(STARTED)` in a Fragment for collecting flows.

## ViewModel creation

- Compose: `viewModel()` from `androidx.lifecycle:lifecycle-viewmodel-compose`; with Hilt,
  `hiltViewModel()`.
- Constructor injection: `class HomeViewModel(private val repo: HomeRepository) : ViewModel()`.
- Without DI, use a `ViewModelProvider.Factory` (`viewModelFactory { initializer { ... } }`).
- Do not pass a `Context` into a ViewModel; pass the repository or application.

## Room

- `@Entity` data class, `@Dao` interface with `@Query`/`@Insert`/`@Update`/`@Delete`, and an abstract
  `@Database(entities = [...], version = N, exportSchema = true)` class.
- Expose `Flow<List<X>>` from DAOs for observable queries; `suspend` functions for one-shot writes.
- **Migrations**: bump `version` and add a `Migration(from, to)` with the SQL (`ALTER TABLE ...`), or
  `AutoMigration` for additive changes. Never ship `fallbackToDestructiveMigration()` in production - it
  wipes user data. Add the migration to `Room.databaseBuilder(...).addMigrations(...)`.
- Room needs KSP (`ksp("androidx.room:room-compiler:<version>")`) plus `room-runtime` and `room-ktx`;
  without the processor the generated `XxxDao_Impl` does not exist and the build fails.
- The database instance should be a singleton (Hilt `@Singleton` module or a manual `object` holder).

## Navigation

- Navigation Compose: `NavHost(navController, startDestination = "home") { composable("home") { ... }; composable("detail/{id}", arguments = listOf(navArgument("id") { type = NavType.StringType })) { ... } }`.
- Read arguments with `backStackEntry.arguments?.getString("id")`; navigate with
  `navController.navigate("detail/$id")`, and pop with `popBackStack()`.
- Pass only IDs/primitive arguments between destinations, not big objects.
- Bottom navigation: use `NavigationBar` + `NavHost`, with `popUpTo(startDestination) { saveState = true }`
  and `launchSingleTop = true` so tabs do not stack.

## Hilt / DI

- `@HiltAndroidApp` on the `Application` class (declared in the manifest), `@AndroidEntryPoint` on
  Activities/Fragments, `@HiltViewModel` on ViewModels.
- `@Module @InstallIn(SingletonComponent::class)` with `@Provides` (for interfaces/third-party types) or
  `@Binds` (implementation of an interface).
- Inject with `@Inject constructor(...)`; annotate the binding with `@Singleton`/`@ActivityScoped` only
  when the lifetime really is that long.
- Hilt needs KSP (`ksp("com.google.dagger:hilt-compiler:<version>")`) and the Hilt Gradle plugin; a
  missing plugin gives "Hilt Android Gradle plugin is applied but no com.google.dagger:hilt-android
  dependency was found" or unresolved generated classes.

## Testing

- ViewModel tests: `run_tests` with `kotlinx-coroutines-test` (`runTest`, `StandardTestDispatcher`),
  a fake repository, and assertions on the `StateFlow` value.
- Repository tests with an in-memory Room database (`Room.inMemoryDatabaseBuilder`) when the module's
  test dependencies allow it.
- Keep the state transitions deterministic: inject a dispatcher instead of using `Dispatchers.IO`
  directly, so tests can control it.
