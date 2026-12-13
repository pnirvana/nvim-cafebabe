package gen.app;

import org.mapstruct.Mapper;
import org.mapstruct.factory.Mappers;

import gen.api.User;
import gen.extra.Extra;

@Mapper
public interface Users {
    Users MAPPER = Mappers.getMapper(Users.class);

    Person person(User user);

    static String greet(User user) {
        return Extra.hello(user.getName());
    }

    static Users direct() {
        return new UsersImpl();
    }
}
