package xakariya.classlink.repository;

import org.springframework.stereotype.Repository;
import xakariya.classlink.domain.model.Utilisateur;

import java.util.Optional;

@Repository
public class UtilisateurRepositoryImpl extends AbstractRepository<Utilisateur> implements UtilisateurRepository {

    public UtilisateurRepositoryImpl(DocumentStore store) {
        super(store, "utilisateurs", Utilisateur.class, Utilisateur::getId, Utilisateur::setId);
    }

    @Override
    public Optional<Utilisateur> findByEmail(String email) {
        if (email == null || email.isBlank()) {
            return Optional.empty();
        }
        return where("email", email.trim().toLowerCase()).stream().findFirst();
    }
}
